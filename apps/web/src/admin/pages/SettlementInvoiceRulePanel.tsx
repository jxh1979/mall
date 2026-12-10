// 文件版本：V0.01
import React from "react";
import { withBase } from "../../basePath";
import { useAdminAction } from "../hooks/useAdminAction";
import { useAdminResource } from "../hooks/useAdminResource";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps } from "../types";

// 第十八批 DN 段第 694 条 694-R3（BSM:1760「税率、税目、发票对象和红冲流程由系统按有效规则配置并保留凭证关联」「所有税费规则和税费调整均须经过财务审核、
// 税务审核、法务审核，再由顶层平台公司的老板最终确认后生效」；BSM:1803「开票的具体规则一律按国家财税相关规定执行」）：开票清单页的「开票规则」区——
// 按往来来源列今天生效的发票项目、税目、开票主体来源、凭证要件、是否对外开票与生效起始日（没有规则的标「开票项目未配置」），列全部版本；
// 财务提交新版本进三审与最高确认，审批没完的可撤回（第十八批 DN 段控制席判定第 5 点）。写操作要 finance.entity_tax.manage（税费规则同一批人）。
// 审批没完的版本只有提交人本人或最高权限能撤回（后端 INVOICE_RULE_SUBMITTER_ONLY），别人看到的撤回钮置灰并写明原因。
type Props = Pick<AdminPageProps, "api" | "user" | "effectivePermissions" | "setActionResult" | "setGlobalError">;

type RuleVersion = {
  id: string; sourceKey: string; incomeType?: string | null; invoiceItemName: string; taxCategory?: string | null;
  evidenceRequired?: string | null; invoiceable: boolean; effectiveFrom?: string | null; reviewStatus: string;
  reason?: string | null; reviewId?: string | null; createdBy?: string | null;
};
type RuleSource = {
  sourceKey: string; sourceLabel: string; subjectSource: string; fixedIncomeType?: string | null; inForce?: RuleVersion | null;
};
type Rules = { sources?: RuleSource[]; versions?: RuleVersion[] };

const BASE = "/api/v1/settlement/invoice-rules";
const MANAGE_PERMS = ["finance.entity_tax.manage"];
const WITHDRAW_HINT = "只有提交人本人或最高权限能撤回";
const STATUS_LABELS: Record<string, string> = {
  pending_review: "财务、税务、法务审核与最高确认中", approved: "已生效", rejected: "已驳回", withdrawn: "已撤回",
};
// 收入类型同税率配置（ENUM:201 每类收入）；「全部收入」只用于企业所得税，不进开票规则。
const INCOME_LABELS: Record<string, string> = KEY_VALUE_LABELS.income_type ?? {};
const INCOME_OPTIONS = Object.entries(INCOME_LABELS).filter(([code]) => code !== "all");
const LINES = { finance_review: "财务最终审批人", tax_review: "税务最终审批人", legal_review: "法务最终审批人" } as const;
type LineCode = keyof typeof LINES;
const LINE_CODES = Object.keys(LINES) as LineCode[];
type FormKey = "sourceKey" | "incomeType" | "invoiceItemName" | "taxCategory" | "evidenceRequired" | "invoiceable" | "effectiveFrom" | "reason" | LineCode;
const EMPTY_FORM: Record<FormKey, string> = {
  sourceKey: "", incomeType: "", invoiceItemName: "", taxCategory: "", evidenceRequired: "", invoiceable: "true", effectiveFrom: "", reason: "",
  finance_review: "", tax_review: "", legal_review: "",
};
const TEXT = {
  loadFailed: "开票规则读取失败",
  required: "请选择来源与收入类型，填写发票项目名称、税目口径、生效起始日期、理由与财务、税务、法务三条线最终审批人。",
};

const label = (map: Record<string, string>, key?: string | null) => (key ? map[key] ?? key : "—");
const nextKey = (prefix: string) => `${prefix}-${Date.now()}`;

/** 结果区只放版本本身。 */
function makeResult(action: string, request: Record<string, unknown>, result: unknown) {
  const row = (result ?? {}) as Partial<RuleVersion>;
  return { action, idempotencyKey: request.idempotencyKey,
    result: { id: row.id, sourceKey: row.sourceKey, effectiveFrom: row.effectiveFrom, reviewStatus: row.reviewStatus } };
}

export function SettlementInvoiceRulePanel({ api, user, effectivePermissions, setActionResult, setGlobalError }: Props) {
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const [rules, setRules] = React.useState<Rules>({});
  const [form, setForm] = React.useState(EMPTY_FORM);

  const resource = useAdminResource(
    async () => setRules((await api.get<Rules>(BASE)) ?? {}),
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed },
  );
  const { busyAction, formError, setFormError, runAction } = useAdminAction({
    reload: resource.reload, setGlobalError, setActionResult, makeResult, fallbackMessage: TEXT.loadFailed,
  });

  const sources = rules.sources ?? [];
  const versions = rules.versions ?? [];
  const sourceLabels = Object.fromEntries(sources.map((s) => [s.sourceKey, s.sourceLabel]));
  const fixed = sources.find((s) => s.sourceKey === form.sourceKey)?.fixedIncomeType ?? null;

  async function submit() {
    if ([form.sourceKey, fixed ?? form.incomeType, form.invoiceItemName, form.taxCategory, form.effectiveFrom, form.reason,
      ...LINE_CODES.map((code) => form[code])].some((value) => !value.trim())) {
      return setFormError(TEXT.required);
    }
    // 业态份额与通用卡来源按业态归收入类，不带收入类型（后端取固定值）。
    const request = {
      idempotencyKey: nextKey("invoice-rule"), sourceKey: form.sourceKey, ...(fixed ? {} : { incomeType: form.incomeType }),
      invoiceItemName: form.invoiceItemName.trim(), taxCategory: form.taxCategory.trim(), evidenceRequired: form.evidenceRequired.trim() || null,
      invoiceable: form.invoiceable === "true", effectiveFrom: form.effectiveFrom, reason: form.reason.trim(), evidenceAttachmentIds: [],
      parallelLines: LINE_CODES.map((lineCode) => ({ lineCode, finalApproverId: form[lineCode].trim() })),
    };
    if (await runAction("invoice_rule_submitted", request, () => api.post(BASE, request))) setForm(EMPTY_FORM);
  }

  function withdraw(row: RuleVersion) {
    const request = { idempotencyKey: nextKey("invoice-rule-withdraw") };
    void runAction("invoice_rule_withdrawn", request, () => api.post(`${BASE}/${encodeURIComponent(row.id)}/withdraw`, request));
  }

  const input = (key: FormKey, text: string, testId: string, type = "text") => (
    <label>{text}<input data-testid={testId} type={type} value={form[key]} onChange={(event) => setForm({ ...form, [key]: event.target.value })} /></label>
  );

  return (
    <section data-testid="settlement-invoice-rule-panel" aria-label="开票规则">
      <h3>开票规则（按往来来源）</h3>
      <p className="admin-muted-action">
        清单每一行的开票项目、税目口径、凭证要件、是否对外开票和收入类型，按该行来源在所属月末生效的开票规则取（业态份额与通用卡按业态归收入类）。规则由财务提交新版本，经财务、税务、法务审核与最高确认后，自生效起始日起用，已生成的行不变。没有规则的来源照样出行、标「开票项目未配置」，配好后作废该行，系统按新规则重出。税率与舍入方式取自「税费申报登记」页「税率配置」页签里生效的税率版本。
      </p>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="settlement-invoice-rule-table">
          <thead>
            <tr><th>来源</th><th>收入类型</th><th>发票项目名称</th><th>税目口径</th><th>开票主体来源</th><th>凭证要件</th><th>是否对外开票</th><th>生效起始日</th></tr>
          </thead>
          <tbody>
            {sources.map((s) => (
              <tr key={s.sourceKey}>
                <td>{s.sourceLabel}</td>
                {s.inForce ? (
                  <>
                    <td>{label(INCOME_LABELS, s.inForce.incomeType)}</td>
                    <td>{s.inForce.invoiceItemName}</td>
                    <td>{s.inForce.taxCategory ?? "—"}</td>
                    <td>{s.subjectSource}</td>
                    <td>{s.inForce.evidenceRequired || "—"}</td>
                    <td>{s.inForce.invoiceable ? "对外开票" : "不开票"}</td>
                    <td>{s.inForce.effectiveFrom ?? "初值（自始有效）"}</td>
                  </>
                ) : (
                  <>
                    <td>{s.fixedIncomeType ? label(INCOME_LABELS, s.fixedIncomeType) : "—"}</td>
                    <td data-testid={`settlement-invoice-rule-unconfigured-${s.sourceKey}`}>开票项目未配置</td>
                    <td>—</td><td>{s.subjectSource}</td><td>—</td><td>—</td><td>—</td>
                  </>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <h4>规则版本</h4>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="settlement-invoice-rule-version-table">
          <thead><tr><th>来源</th><th>生效起始日</th><th>发票项目名称</th><th>税目口径</th><th>状态</th><th>理由</th><th>审批单</th><th>操作</th></tr></thead>
          <tbody>
            {versions.map((v) => (
              <tr key={v.id} data-testid={`settlement-invoice-rule-version-${v.id}`}>
                <td>{label(sourceLabels, v.sourceKey)}</td>
                <td>{v.effectiveFrom ?? "初值（自始有效）"}</td>
                <td>{v.invoiceItemName}</td>
                <td>{v.taxCategory ?? "—"}</td>
                <td>{STATUS_LABELS[v.reviewStatus] ?? "状态待核实"}</td>
                <td>{v.reason ?? "—"}</td>
                <td>{v.reviewId ? <a href={withBase(`/admin/governance/approval-chain?review_id=${encodeURIComponent(v.reviewId)}`)}>查看审批链</a> : "—"}</td>
                <td>
                  {v.reviewStatus === "pending_review" ? (
                    <>
                      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                        disabled={busyAction !== "" || (v.createdBy !== user.id && !isMaster)} disabledHint={v.createdBy !== user.id && !isMaster ? WITHDRAW_HINT : undefined}
                        data-testid={`settlement-invoice-rule-withdraw-${v.id}`} onClick={() => withdraw(v)}>撤回</PermissionButton>
                      {v.createdBy !== user.id && !isMaster ? (
                        <span className="admin-muted-action" data-testid={`settlement-invoice-rule-withdraw-hint-${v.id}`}>{WITHDRAW_HINT}</span>
                      ) : null}
                    </>
                  ) : null}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className="admin-form-row" data-testid="settlement-invoice-rule-form">
        <label>来源
          <select data-testid="settlement-invoice-rule-source" value={form.sourceKey}
            onChange={(event) => setForm({ ...form, sourceKey: event.target.value })}>
            <option value="">请选择来源</option>
            {sources.map((s) => <option key={s.sourceKey} value={s.sourceKey}>{s.sourceLabel}</option>)}
          </select>
        </label>
        <label>收入类型
          <select data-testid="settlement-invoice-rule-income" value={fixed ?? form.incomeType} disabled={fixed !== null}
            onChange={(event) => setForm({ ...form, incomeType: event.target.value })}>
            <option value="">请选择收入类型</option>
            {INCOME_OPTIONS.map(([code, text]) => <option key={code} value={code}>{text}</option>)}
          </select>
          {fixed ? <span className="admin-muted-action">按业态归收入类，不可改</span> : null}
        </label>
        {input("invoiceItemName", "发票项目名称", "settlement-invoice-rule-name")}
        {input("taxCategory", "税目口径", "settlement-invoice-rule-tax")}
        {input("evidenceRequired", "凭证要件", "settlement-invoice-rule-evidence")}
        <label>是否对外开票
          <select data-testid="settlement-invoice-rule-invoiceable" value={form.invoiceable}
            onChange={(event) => setForm({ ...form, invoiceable: event.target.value })}>
            <option value="true">对外开票</option>
            <option value="false">不开票</option>
          </select>
        </label>
        {input("effectiveFrom", "生效起始日期", "settlement-invoice-rule-from", "date")}
        {input("reason", "理由", "settlement-invoice-rule-reason")}
        {LINE_CODES.map((code) => <React.Fragment key={code}>{input(code, LINES[code], `settlement-invoice-rule-${code}`)}</React.Fragment>)}
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS} disabled={busyAction !== ""}
          data-testid="settlement-invoice-rule-submit" onClick={() => void submit()}>提交新版本</PermissionButton>
      </div>
      {formError ? <p role="alert" className="admin-inline-error" data-testid="settlement-invoice-rule-error">{formError}</p> : null}
    </section>
  );
}
