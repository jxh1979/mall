import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { BoundsInputs, inBounds } from "../components/BoundsInputs";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";
import { PermissionButton } from "../security/Can";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { RowDetailDrawer, cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { useScopeBusinessDate } from "../hooks/useScopeBusinessDate";
import { EFFECTIVE_FROM_REQUIRED, SavedNotice, VersionCells, VersionHeads, WithdrawDraft, isInUse, savedText, versionFields, type ConfigVersion } from "./configVersions";

// 退款分级授权配置行（后端 RefundAuthorityLimitRecord / RefundAutoRuleRecord，客户端 unwrap 已 camel 化）。
type RefundLimitRow = ConfigVersion & {
  subjectType: string;
  subjectId: string;
  refundDomain: string;
  limitAmountCent: number;
  minLimitAmountCent?: number | null;
  maxLimitAmountCent?: number | null;
  projectId?: string | null;
};
type RefundRuleRow = ConfigVersion & {
  refundDomain: string;
  ruleType: string;
  enabled: boolean;
  projectId?: string | null;
};

const DOMAINS = ["ticket", "bar", "finance", "all"];
const MANAGE = ["refund.authority.manage"];
// editing＝从在用那一版带出来的：员工、退款域、规则类型和它的综合体不能改，提交的是新的一版。
const BLANK_LIMIT = { editing: false, subjectType: "staff", subjectId: "", refundDomain: "all", projectId: null as string | null, limitYuan: "", min: "", max: "", effectiveFrom: "" };
const BLANK_RULE = { editing: false, refundDomain: "all", ruleType: "", projectId: null as string | null, enabled: true, effectiveFrom: "" };
const yuan = (cent?: number | null) => (cent == null ? "" : String(cent / 100));
// 第 1100 条 1100-R6（BSM:521；规矩 112）：上下限空＝还没填。
const boundsText = (row: RefundLimitRow) => row.minLimitAmountCent == null || row.maxLimitAmountCent == null
  ? "没填" : `${(row.minLimitAmountCent / 100).toFixed(2)}～${(row.maxLimitAmountCent / 100).toFixed(2)}`;

/**
 * 退款分级授权配置页（ADM-FIN-003，Stage C，审计 A2 闭环）：平台管理员维护员工退款额度 + 自动放行规则，
 * 替代手工改库；配好后开启功能标志 refund.tiered_authorization.enabled 即分级授权生效（额度用于门票和酒吧退款；酒吧另外每笔都要主管复核，
 * 财务看付款确认）。仅 refund.authority.manage 可改（决定谁能退多少、哪些自动放行，安全敏感）。
 * 第 1136 条 1136-R8：每次提交都是新的一版，填生效起始日期、换人复核转正。
 */
export function RefundAuthorityPage({ api, user, setActionResult, setGlobalError, effectivePermissions }: AdminPageProps) {
  const [limits, setLimits] = React.useState<RefundLimitRow[]>([]);
  const [rules, setRules] = React.useState<RefundRuleRow[]>([]);
  // 行明细抽屉：整行可点 -> 该额度/规则完整字段（主体/退款域/规则类型均中文·金额¥）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);
  const [limitForm, setLimitForm] = React.useState(BLANK_LIMIT);
  const [ruleForm, setRuleForm] = React.useState(BLANK_RULE);
  const [notice, setNotice] = React.useState({ at: "", text: "" });
  const limitMinDate = useScopeBusinessDate(api, limitForm.projectId, null, true);
  // 引导式流程 phase-6：新增退款规则收起为主按钮 + 分步引导弹窗（退款额度表单不动）。
  const [ruleOpen, setRuleOpen] = React.useState(false);
  const [ruleError, setRuleError] = React.useState("");
  const [ruleSubmitting, setRuleSubmitting] = React.useState(false);
  const ruleMinDate = useScopeBusinessDate(api, ruleForm.projectId, null, ruleOpen);

  const { loading, error, reload } = useAdminResource(
    async () => {
      const [limitRows, ruleRows] = await Promise.all([
        api.get<RefundLimitRow[]>("/api/v1/finance/refund-authority/limits"),
        api.get<RefundRuleRow[]>("/api/v1/finance/refund-authority/rules"),
      ]);
      setLimits(limitRows ?? []);
      setRules(ruleRows ?? []);
    },
    { onError: setGlobalError, fallbackMessage: "退款分级授权配置读取失败" },
  );

  async function saveLimit() {
    const cent = Math.round(Number(limitForm.limitYuan) * 100);
    if (!limitForm.subjectId.trim() || !Number.isFinite(cent) || cent < 0) {
      setGlobalError("请填写员工编号与非负的单笔额度（元）");
      return;
    }
    if (!inBounds(limitForm.limitYuan, limitForm.min, limitForm.max)) {
      setGlobalError("请填写单笔额度的下限和上限（元），下限不小于 0，额度须在上下限内");
      return;
    }
    if (!limitForm.effectiveFrom) {
      setGlobalError(EFFECTIVE_FROM_REQUIRED);
      return;
    }
    setGlobalError(null);
    try {
      const saved = await api.post<ConfigVersion>("/api/v1/finance/refund-authority/limits", {
        subjectType: limitForm.subjectType,
        subjectId: limitForm.subjectId.trim(),
        refundDomain: limitForm.refundDomain,
        projectId: limitForm.projectId,
        limitAmountCent: cent,
        minLimitAmountCent: Math.round(Number(limitForm.min) * 100),
        maxLimitAmountCent: Math.round(Number(limitForm.max) * 100),
        effectiveFrom: limitForm.effectiveFrom,
      });
      setNotice({ at: "limit", text: savedText(saved) });
      setActionResult({ action: "refund_limit_saved", subjectId: limitForm.subjectId.trim(), limitAmountCent: cent });
      setLimitForm(BLANK_LIMIT);
      void reload();
    } catch (actionError) {
      setGlobalError(actionError instanceof Error ? actionError.message : "退款额度提交失败");
    }
  }

  function openRule(form: typeof BLANK_RULE) {
    setRuleForm(form);
    setRuleError("");
    setRuleOpen(true);
  }

  // 退款规则校验（步内 + 提交双保险）。
  function ruleProblem() {
    if (!ruleForm.ruleType.trim()) return "请填写规则类型，如 expired_unused";
    return ruleForm.effectiveFrom ? null : EFFECTIVE_FROM_REQUIRED;
  }

  async function saveRule() {
    const problem = ruleProblem();
    if (problem) {
      setRuleError(problem);
      return;
    }
    setRuleSubmitting(true);
    try {
      const saved = await api.post<ConfigVersion>("/api/v1/finance/refund-authority/rules", {
        refundDomain: ruleForm.refundDomain,
        ruleType: ruleForm.ruleType.trim(),
        enabled: ruleForm.enabled,
        projectId: ruleForm.projectId,
        effectiveFrom: ruleForm.effectiveFrom,
      });
      setNotice({ at: "rule", text: savedText(saved) });
      setActionResult({ action: "refund_rule_saved", ruleType: ruleForm.ruleType.trim(), enabled: ruleForm.enabled });
      setRuleOpen(false);
      void reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "退款规则提交失败";
      setRuleError(message);
      setGlobalError(message);
    } finally {
      setRuleSubmitting(false);
    }
  }

  function openLimitDetail(row: RefundLimitRow) {
    setDetail({
      title: `员工自助退款额度 · ${row.subjectId}`,
      fields: [
        { label: "主体", value: formatBusinessStatus(row.subjectType) },
        { label: "员工编号", value: row.subjectId },
        { label: "退款域", value: formatBusinessStatus(row.refundDomain) },
        { label: "单笔额度（元）", value: `¥${(row.limitAmountCent / 100).toFixed(2)}` },
        { label: "额度上下限（元）", value: boundsText(row) },
        ...versionFields(row),
        { label: "配置编号", value: row.id },
      ],
    });
  }

  function openRuleDetail(row: RefundRuleRow) {
    setDetail({
      title: `退款自动放行规则 · ${formatBusinessStatus(row.ruleType)}`,
      fields: [
        { label: "退款域", value: formatBusinessStatus(row.refundDomain) },
        { label: "规则类型", value: formatBusinessStatus(row.ruleType) },
        { label: "启用", value: row.enabled ? "是" : "否" },
        ...versionFields(row),
        { label: "配置编号", value: row.id },
      ],
    });
  }

  return (
    <section data-testid="refund-authority-page">
      <AdminPageHeader
        title="退款分级授权"
        description="配置员工退款额度与自动放行规则。仅平台管理员可改（决定谁能退多少、哪些自动放行），改动由另一位同事在结算配置中心复核转正；配好后开启功能标志即分级授权生效。额度用于门票和酒吧退款；酒吧退款另外每笔都要主管复核，财务退款看付款确认。"
      />
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        <h3>员工自助退款额度</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="refund-limits-table">
            <thead>
              <tr>
                <th>主体</th>
                <th>员工编号</th>
                <th>退款域</th>
                <th>单笔额度（元）</th>
                <th>上下限（元）</th>
                <VersionHeads />
                <th>操作</th>
              <th>详情</th></tr>
            </thead>
            <tbody>
              {limits.length === 0 ? <tr><td colSpan={99} className="admin-empty-cell">暂无额度配置，点「新增额度」开始</td></tr> : null}
              {limits.map((row) => (
                <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`refund-limit-${row.id}`}
                  onClick={() => openLimitDetail(row)}
                  onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openLimitDetail(row); } }}>
                  <td>{formatBusinessStatus(row.subjectType)}</td>
                  <td>{row.subjectId}</td>
                  <td>{formatBusinessStatus(row.refundDomain)}</td>
                  <td>{(row.limitAmountCent / 100).toFixed(2)}</td>
                  <td>{boundsText(row)}</td>
                  <VersionCells row={row} />
                  <td onClick={(event) => event.stopPropagation()} onKeyDown={(event) => event.stopPropagation()}>
                    {isInUse(row) ? <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`refund-limit-edit-${row.id}`}
                      onClick={() => setLimitForm({ editing: true, subjectType: row.subjectType, subjectId: row.subjectId, refundDomain: row.refundDomain, projectId: row.projectId ?? null,
                        limitYuan: yuan(row.limitAmountCent), min: yuan(row.minLimitAmountCent), max: yuan(row.maxLimitAmountCent), effectiveFrom: "" })}>修改</PermissionButton> : null}
                    <WithdrawDraft api={api} user={user} effectivePermissions={effectivePermissions} setGlobalError={setGlobalError} permissions={MANAGE}
                      configType="refund_authority_limit" row={row} onDone={() => { setNotice({ at: "", text: "" }); void reload(); }} />
                  </td>
                <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看员工自助退款额度详情" onClick={(event) => { event.stopPropagation(); openLimitDetail(row); }}>查看详情</button></td></tr>
              ))}
            </tbody>
          </table>
        </div>
        <div className="admin-inline-form" data-testid="refund-limit-form">
          <input
            aria-label="员工编号"
            placeholder="员工编号"
            disabled={limitForm.editing}
            value={limitForm.subjectId}
            onChange={(event) => setLimitForm({ ...limitForm, subjectId: event.target.value })}
          />
          <select
            aria-label="退款域"
            disabled={limitForm.editing}
            value={limitForm.refundDomain}
            onChange={(event) => setLimitForm({ ...limitForm, refundDomain: event.target.value })}
          >
            {DOMAINS.map((domain) => (
              <option key={domain} value={domain}>
                {domain}
              </option>
            ))}
          </select>
          <input
            aria-label="单笔额度（元）"
            type="number"
            min="0"
            placeholder="单笔额度（元）"
            value={limitForm.limitYuan}
            onChange={(event) => setLimitForm({ ...limitForm, limitYuan: event.target.value })}
          />
          <BoundsInputs name="额度" unit="元" min={limitForm.min} max={limitForm.max} testId="refund-limit" onChange={(min, max) => setLimitForm({ ...limitForm, min, max })} />
          <label>生效起始日期<input data-testid="refund-limit-effective-from" type="date" min={limitMinDate} value={limitForm.effectiveFrom}
            onChange={(event) => setLimitForm({ ...limitForm, effectiveFrom: event.target.value })} /></label>
          <PermissionButton
            permissionsState={effectivePermissions}
            permissions={MANAGE}
            data-testid="refund-limit-save"
            onClick={() => void saveLimit()}
          >
            提交额度
          </PermissionButton>
          {limitForm.editing ? <button type="button" data-testid="refund-limit-cancel" onClick={() => setLimitForm(BLANK_LIMIT)}>取消修改</button> : null}
          <span className="admin-muted-action">要收回就填 0。</span>
        </div>
        <SavedNotice text={notice.at === "limit" ? notice.text : ""} />

        <h3>退款自动放行规则</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="refund-rules-table">
            <thead>
              <tr>
                <th>退款域</th>
                <th>规则类型</th>
                <th>启用</th>
                <VersionHeads />
                <th>操作</th>
              <th>详情</th></tr>
            </thead>
            <tbody>
              {rules.length === 0 ? <tr><td colSpan={99} className="admin-empty-cell">暂无规则配置</td></tr> : null}
              {rules.map((row) => (
                <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`refund-rule-${row.id}`}
                  onClick={() => openRuleDetail(row)}
                  onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openRuleDetail(row); } }}>
                  <td>{formatBusinessStatus(row.refundDomain)}</td>
                  <td>{formatBusinessStatus(row.ruleType)}</td>
                  <td>{row.enabled ? "是" : "否"}</td>
                  <VersionCells row={row} />
                  <td onClick={(event) => event.stopPropagation()} onKeyDown={(event) => event.stopPropagation()}>
                    {isInUse(row) ? (
                      <PermissionButton
                        permissionsState={effectivePermissions}
                        permissions={MANAGE}
                        data-testid={`refund-rule-toggle-${row.id}`}
                        onClick={() => openRule({ editing: true, refundDomain: row.refundDomain, ruleType: row.ruleType, projectId: row.projectId ?? null, enabled: !row.enabled, effectiveFrom: "" })}
                      >
                        {row.enabled ? "停用" : "启用"}
                      </PermissionButton>
                    ) : null}
                    <WithdrawDraft api={api} user={user} effectivePermissions={effectivePermissions} setGlobalError={setGlobalError} permissions={MANAGE}
                      configType="refund_auto_rule" row={row} onDone={() => { setNotice({ at: "", text: "" }); void reload(); }} />
                  </td>
                <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看退款自动放行规则详情" onClick={(event) => { event.stopPropagation(); openRuleDetail(row); }}>查看详情</button></td></tr>
              ))}
            </tbody>
          </table>
        </div>
        <div className="admin-form-row" data-testid="refund-rule-form">
          <PermissionButton
            permissionsState={effectivePermissions}
            permissions={MANAGE}
            data-testid="refund-rule-create-open"
            onClick={() => openRule(BLANK_RULE)}
          >
            ＋ 新增退款规则
          </PermissionButton>
          <span className="admin-muted-action">额度用于门票和酒吧退款；酒吧退款另外每笔都要主管复核，财务退款看付款确认。</span>
        </div>
        <SavedNotice text={notice.at === "rule" ? notice.text : ""} />
        <GuidedFlowModal
          open={ruleOpen}
          title={ruleForm.editing ? `${ruleForm.enabled ? "启用" : "停用"}退款规则` : "新增退款规则"}
          testId="refund-rule-guided"
          submitTestId="refund-rule-add"
          submitLabel={ruleForm.enabled ? "启用规则" : "停用规则"}
          submitting={ruleSubmitting}
          error={ruleError || undefined}
          onClose={() => setRuleOpen(false)}
          onSubmit={() => void saveRule()}
          steps={[
            {
              title: "规则设置",
              description: ruleForm.editing ? "填写从哪天起。" : "选择退款域，填写规则类型和从哪天起。",
              validate: ruleProblem,
              content: (
                <>
                  <label>退款域<select aria-label="规则退款域" disabled={ruleForm.editing} value={ruleForm.refundDomain} onChange={(event) => setRuleForm({ ...ruleForm, refundDomain: event.target.value })}>
                    {DOMAINS.map((domain) => (<option key={domain} value={domain}>{domain}</option>))}
                  </select></label>
                  <label>规则类型<input aria-label="规则类型" placeholder="规则类型，如 expired_unused" disabled={ruleForm.editing} value={ruleForm.ruleType} onChange={(event) => setRuleForm({ ...ruleForm, ruleType: event.target.value })} /></label>
                  <label>生效起始日期<input data-testid="refund-rule-effective-from" type="date" min={ruleMinDate} value={ruleForm.effectiveFrom}
                    onChange={(event) => setRuleForm({ ...ruleForm, effectiveFrom: event.target.value })} /></label>
                </>
              ),
            },
          ]}
          summary={[
            { label: "退款域", value: formatBusinessStatus(ruleForm.refundDomain) },
            { label: "规则类型", value: ruleForm.ruleType.trim() || "未填写" },
            { label: "启用", value: ruleForm.enabled ? "是" : "否" },
            { label: "生效起始日期", value: cnDate(ruleForm.effectiveFrom) },
          ]}
        />
      </AdminDataState>
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </section>
  );
}
