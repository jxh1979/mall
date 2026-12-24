import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { BoundsInputs, inBounds } from "../components/BoundsInputs";
import { loadSecondaryIfPermitted, useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";
import { PermissionButton, useCan } from "../security/Can";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { RowDetailDrawer, type RowDetailField } from "../components/RowDetailDrawer";
import { useScopeBusinessDate } from "../hooks/useScopeBusinessDate";
import { EFFECTIVE_FROM_REQUIRED, SavedNotice, VersionCells, VersionHeads, WithdrawDraft, isInUse, savedText, versionFields, type ConfigVersion } from "./configVersions";
import { personText } from "./FinanceFourFlowConfigPanel";

// 退款分级授权配置行（后端 RefundAuthorizationConfigService.LimitRow，客户端 unwrap 已 camel 化）。
type RefundLimitRow = ConfigVersion & {
  subjectType: string;
  subjectId: string;
  subjectName?: string | null;
  refundDomain: string;
  limitAmountCent: number;
  minLimitAmountCent?: number | null;
  maxLimitAmountCent?: number | null;
  projectId?: string | null;
};
type StaffRow = { id: string; userId?: string | null; name: string; registrationStatus?: string; employmentStatus?: string };

const DOMAINS = ["ticket", "bar", "finance", "all"];
const MANAGE = ["refund.authority.manage"];
const STAFF_VIEW = ["staff.profile.view"];
// editing＝从在用那一版带出来的：员工、退款域和它的综合体不能改，提交的是新的一版。
const BLANK_LIMIT = { editing: false, subjectType: "staff", subjectId: "", refundDomain: "all", projectId: null as string | null, limitYuan: "", min: "", max: "", effectiveFrom: "" };
const yuan = (cent?: number | null) => (cent == null ? "" : String(cent / 100));
// 第 1100 条 1100-R6（BSM:521；规矩 112）：上下限空＝还没填。
const boundsText = (row: RefundLimitRow) => row.minLimitAmountCent == null || row.maxLimitAmountCent == null
  ? "没填" : `${(row.minLimitAmountCent / 100).toFixed(2)}～${(row.maxLimitAmountCent / 100).toFixed(2)}`;

/**
 * 退款分级授权配置页（ADM-FIN-003，Stage C，审计 A2 闭环）：平台管理员维护员工退款额度，
 * 替代手工改库；配好后开启功能标志 refund.tiered_authorization.enabled 即分级授权生效（额度用于门票和酒吧退款；酒吧另外每笔都要主管复核，
 * 财务看付款确认）。仅 refund.authority.manage 可改（决定谁能退多少，安全敏感）。
 * 第 1136 条 1136-R8：每次提交都是新的一版，填生效起始日期、换人复核转正。
 */
export function RefundAuthorityPage({ api, user, setActionResult, setGlobalError, effectivePermissions }: AdminPageProps) {
  const [limits, setLimits] = React.useState<RefundLimitRow[]>([]);
  const [staff, setStaff] = React.useState<StaffRow[]>([]);
  const canSeeStaff = useCan(effectivePermissions, STAFF_VIEW);
  // 行明细抽屉：整行可点 -> 该额度完整字段（主体/退款域均中文·金额¥）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);
  const [limitForm, setLimitForm] = React.useState(BLANK_LIMIT);
  const [notice, setNotice] = React.useState("");
  const limitMinDate = useScopeBusinessDate(api, limitForm.projectId, null, true);
  // 财务岗通常看不到员工档案：候选为空，照样按账号填；姓名由额度列表带出。
  const subjectName = staff.find((row) => row.userId === limitForm.subjectId.trim())?.name ?? limits.find((row) => row.subjectId === limitForm.subjectId.trim())?.subjectName;

  const { loading, error, reload } = useAdminResource(
    async () => {
      const [limitRows, staffRows] = await Promise.all([
        api.get<RefundLimitRow[]>("/api/v1/finance/refund-authority/limits"),
        loadSecondaryIfPermitted(canSeeStaff, () => api.get<StaffRow[]>("/api/v1/staff/profiles"), []),
      ]);
      setLimits(limitRows ?? []);
      setStaff(staffRows.data.filter((row) => row.userId && row.registrationStatus === "approved" && ["employed", "trial"].includes(row.employmentStatus ?? "")));
    },
    { onError: setGlobalError, fallbackMessage: "退款分级授权配置读取失败" },
  );

  async function saveLimit() {
    const cent = Math.round(Number(limitForm.limitYuan) * 100);
    if (!limitForm.subjectId.trim() || !Number.isFinite(cent) || cent < 0) {
      setGlobalError("请选择员工，并填写非负的单笔额度（元）");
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
      setNotice(savedText(saved));
      setActionResult({ action: "refund_limit_saved", subjectId: limitForm.subjectId.trim(), limitAmountCent: cent });
      setLimitForm(BLANK_LIMIT);
      void reload();
    } catch (actionError) {
      setGlobalError(actionError instanceof Error ? actionError.message : "退款额度提交失败");
    }
  }

  function openLimitDetail(row: RefundLimitRow) {
    setDetail({
      title: `员工自助退款额度 · ${personText(row.subjectName, row.subjectId)}`,
      fields: [
        { label: "主体", value: formatBusinessStatus(row.subjectType) },
        { label: "员工", value: personText(row.subjectName, row.subjectId) },
        { label: "退款域", value: formatBusinessStatus(row.refundDomain) },
        { label: "单笔额度（元）", value: `¥${(row.limitAmountCent / 100).toFixed(2)}` },
        { label: "额度上下限（元）", value: boundsText(row) },
        ...versionFields(row),
        { label: "配置编号", value: row.id },
      ],
    });
  }

  return (
    <section data-testid="refund-authority-page">
      <AdminPageHeader
        title="退款分级授权"
        description="配置员工退款额度。仅平台管理员可改（决定谁能退多少），改动由另一位同事在结算配置中心复核转正；配好后开启功能标志即分级授权生效。额度用于门票和酒吧退款；酒吧退款另外每笔都要主管复核，财务退款看付款确认。"
      />
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        <h3>员工自助退款额度</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="refund-limits-table">
            <thead>
              <tr>
                <th>主体</th>
                <th>员工</th>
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
                  <td>{personText(row.subjectName, row.subjectId)}</td>
                  <td>{formatBusinessStatus(row.refundDomain)}</td>
                  <td>{(row.limitAmountCent / 100).toFixed(2)}</td>
                  <td>{boundsText(row)}</td>
                  <VersionCells row={row} />
                  <td onClick={(event) => event.stopPropagation()} onKeyDown={(event) => event.stopPropagation()}>
                    {isInUse(row) ? <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`refund-limit-edit-${row.id}`}
                      onClick={() => setLimitForm({ editing: true, subjectType: row.subjectType, subjectId: row.subjectId, refundDomain: row.refundDomain, projectId: row.projectId ?? null,
                        limitYuan: yuan(row.limitAmountCent), min: yuan(row.minLimitAmountCent), max: yuan(row.maxLimitAmountCent), effectiveFrom: "" })}>修改</PermissionButton> : null}
                    <WithdrawDraft api={api} user={user} effectivePermissions={effectivePermissions} setGlobalError={setGlobalError} permissions={MANAGE}
                      configType="refund_authority_limit" row={row} onDone={() => { setNotice(""); void reload(); }} />
                  </td>
                <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看员工自助退款额度详情" onClick={(event) => { event.stopPropagation(); openLimitDetail(row); }}>查看详情</button></td></tr>
              ))}
            </tbody>
          </table>
        </div>
        <div className="admin-inline-form" data-testid="refund-limit-form">
          <input
            aria-label="员工"
            placeholder="员工账号"
            list="refund-limit-staff"
            disabled={limitForm.editing}
            value={limitForm.subjectId}
            onChange={(event) => setLimitForm({ ...limitForm, subjectId: event.target.value })}
          />
          <datalist id="refund-limit-staff">{staff.map((row) => <option key={row.id} value={row.userId ?? ""}>{personText(row.name, row.userId)}</option>)}</datalist>
          {subjectName ? <span data-testid="refund-limit-subject">{personText(subjectName, limitForm.subjectId.trim())}</span> : null}
          <select
            aria-label="退款域"
            disabled={limitForm.editing}
            value={limitForm.refundDomain}
            onChange={(event) => setLimitForm({ ...limitForm, refundDomain: event.target.value })}
          >
            {DOMAINS.map((domain) => (
              <option key={domain} value={domain}>
                {formatBusinessStatus(domain)}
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
        <SavedNotice text={notice} />
      </AdminDataState>
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </section>
  );
}
