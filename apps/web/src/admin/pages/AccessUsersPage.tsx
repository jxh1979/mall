// 文件版本：V0.10
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { loadSecondary, loadSecondaryIfPermitted, useAdminResource, type SecondaryResource } from "../hooks/useAdminResource";
import { hasPermissions } from "../security/PermissionGate";
import { accountText, accountTextById, shortId } from "../format/ids";
import type { AccessUserRow, AdminPageProps, AuditDataWindowRow, BusinessEntityRow, GovernanceProjectRow, PermissionDefinitionRow, PermissionTemplateRow } from "../types";
import { PermissionButton } from "../security/Can";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { RowDetailDrawer, type RowDetailField } from "../components/RowDetailDrawer";
import { FormModal } from "../components/FormModal";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { MetricDetailLink, useMetricKpiValue } from "../components/MetricDetailEntry";
import { APPROVAL_ROUTES, approvalNamesIn, isAuditTemplate } from "./permissionTemplateApproval";

function templateLabel(template: PermissionTemplateRow) {
  return template.templateName ?? template.name ?? template.id;
}

// M038-001：开通方式按后端现有取值在页内给中文（公共字典无这两个键）。
const CREATED_VIA_LABELS: Record<string, string> = { manual_admin: "后台手动录入", legacy: "历史账号" };
function createdViaLabel(code: string): string {
  return CREATED_VIA_LABELS[code] ?? formatBusinessStatus(code);
}

// 不挂综合体的外部协作账号归平台公司（后端 access_users.organization_id 的固定值）。
const PLATFORM_COMPANY = "platform-company";
type MerchantOption = { id: string; merchantName?: string };

export function AccessUsersPage({ api, user, setActionResult, setGlobalError, effectivePermissions, focusObjectId, navigateTo }: AdminPageProps) {
  const [rows, setRows] = React.useState<AccessUserRow[]>([]);
  const [templates, setTemplates] = React.useState<PermissionTemplateRow[]>([]);
  const [templateNotice, setTemplateNotice] = React.useState<string | null>(null);
  const [username, setUsername] = React.useState("");
  const [password, setPassword] = React.useState("");
  // 第十八批 FJ 段第 852 条：员工用手机号登录，注册申请须带手机号。
  const [staffPhone, setStaffPhone] = React.useState("");
  const [accountType, setAccountType] = React.useState("staff");
  const [consentReference, setConsentReference] = React.useState("");
  const [evidenceAttachmentIds, setEvidenceAttachmentIds] = React.useState("");
  const [organizationId, setOrganizationId] = React.useState("");
  const [merchantId, setMerchantId] = React.useState("");
  // 归属下拉：清单读不到时只剩本人的综合体、本店可选，notice 写明为什么。
  const [projects, setProjects] = React.useState<SecondaryResource<GovernanceProjectRow[]>>({ data: [], notice: null });
  const [merchants, setMerchants] = React.useState<SecondaryResource<MerchantOption[]>>({ data: [], notice: null });
  // AUD-033: 账号绑外部协作机构(此前 partner_org_id 无任何后台入口,顶层外包账号绑不到机构)。
  const [partnerOrgs, setPartnerOrgs] = React.useState<Array<{ id: string; orgName?: string; orgCategory?: string; status?: string }>>([]);
  const [bindUserId, setBindUserId] = React.useState("");
  const [bindOrgId, setBindOrgId] = React.useState("");
  const [bindBusy, setBindBusy] = React.useState(false);
  // 第十八批 BX 段第 372 条 372-R5（第十八批裁决 77「开外审权限必须划定数据起止日期」）：外审数据时段（按账号对上）与划定区。
  const [auditWindows, setAuditWindows] = React.useState<Record<string, AuditDataWindowRow>>({});
  const [auditWindowNotice, setAuditWindowNotice] = React.useState<string | null>(null);
  const [windowUserId, setWindowUserId] = React.useState("");
  const [windowFrom, setWindowFrom] = React.useState("");
  const [windowTo, setWindowTo] = React.useState("");
  const [windowBusy, setWindowBusy] = React.useState(false);
  // 第十八批 FJ 段第 852 条：员工忘了密码，在本页给该账号重置。
  const [resetTarget, setResetTarget] = React.useState<AccessUserRow | null>(null);
  const [resetPassword, setResetPassword] = React.useState("");
  const [resetError, setResetError] = React.useState("");
  const [resetBusy, setResetBusy] = React.useState(false);
  const [status, setStatus] = React.useState("active");
  const [selectedTemplateId, setSelectedTemplateId] = React.useState("");
  // 第十八批 DK 段第 605 条 605-R1：权限字典（须审批标记与中文名），只用来给新建弹窗的模板下拉预先变灰。
  const [permissionDictionary, setPermissionDictionary] = React.useState<PermissionDefinitionRow[]>([]);
  // 第 606 条 606-R1（规矩 55）：选外审模板时一并填的可查看数据起止日期。
  const [newWindowFrom, setNewWindowFrom] = React.useState("");
  const [newWindowTo, setNewWindowTo] = React.useState("");
  // 组织 / 商户显名字典（页面级拉取，失败降级回 ID）。
  const [orgNames, setOrgNames] = React.useState<Record<string, string>>({});
  const [merchantNames, setMerchantNames] = React.useState<Record<string, string>>({});
  const [formError, setFormError] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  // 引导式创建流（一期范式）：新建账号收起为主按钮 → 分步弹窗 → 确认创建。
  const [createOpen, setCreateOpen] = React.useState(false);
  // 行明细抽屉：整行可点 → 该员工账号完整字段（账号类型/状态中文·组织商户显名）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);

  // 无权限副资源不请求（根因修）：权限模板端点需 access.permission_template.view，页面基础权限 access.user.view 不含之。
  const canPermissionTemplates = hasPermissions(effectivePermissions, ["access.permission_template.view"]);
  const canViewUsers = hasPermissions(effectivePermissions, ["access.user.view"]);
  const canPermissionView = hasPermissions(effectivePermissions, ["access.permission.view"]);
  const { loading, error, reload } = useAdminResource(
    async () => {
      // 副资源容错（外包页范式）：权限模板仅供创建账号时套用（下拉选项），可能因权限/500 单独失败——
      // 降级为空（下拉仅剩「暂不赋权」）+ 区块提示，不拖垮员工账号主列表。
      // 原第三个 /access/permissions 拉取结果从未被使用却会拖垮整页（一失败即整页白屏），已删除；605-R1 起按 access.permission.view
      // 走副资源容错再读（用须审批标记给模板下拉预先变灰），读不到就降级为点了才提示。
      const [users, templatesRes, windowsRes, dictionaryRes] = await Promise.all([
        api.get<AccessUserRow[]>("/api/v1/access/users"),
        loadSecondaryIfPermitted(canPermissionTemplates, () => api.get<PermissionTemplateRow[]>("/api/v1/access/permission-templates"), [] as PermissionTemplateRow[]),
        loadSecondaryIfPermitted(canViewUsers, () => api.get<AuditDataWindowRow[]>("/api/v1/access/audit-data-windows"), [] as AuditDataWindowRow[]),
        loadSecondaryIfPermitted(canPermissionView, () => api.get<PermissionDefinitionRow[]>("/api/v1/access/permissions"), [] as PermissionDefinitionRow[]),
      ]);
      setRows(users);
      setAuditWindows(Object.fromEntries(windowsRes.data.map((entry) => [entry.userId, entry])));
      setAuditWindowNotice(windowsRes.notice);
      setTemplates(templatesRes.data);
      setTemplateNotice(templatesRes.notice);
      setPermissionDictionary(dictionaryRes.data); // 606-R1：模板下拉默认「暂不赋权」，不再取第一项（可能落在变灰项上）
      // 四份清单各要各的权限，一份读不到不影响其余；读不到名称的归属显示编号尾 8 位。
      const [entityRes, merchantRes, projectRes, partnerRes] = await Promise.all([
        loadSecondary(() => api.get<BusinessEntityRow[]>("/api/v1/platform/business-entities"), []),
        loadSecondary(() => api.get<MerchantOption[]>("/api/v1/platform/merchants"), user.merchantId ? [{ id: user.merchantId, merchantName: "本店" }] : []),
        loadSecondary(() => api.get<GovernanceProjectRow[]>("/api/v1/platform/projects"),
          user.organizationId && user.organizationId !== PLATFORM_COMPANY ? [{ id: user.organizationId, name: "本人所属组织" }] : []),
        loadSecondary(() => api.get<Array<{ id: string; orgName?: string; orgCategory?: string; status?: string }>>("/api/v1/partner/orgs"), []),
      ]);
      setOrgNames(Object.fromEntries([[user.organizationId ?? "", "本人所属组织"], [PLATFORM_COMPANY, "平台公司"], ...projectRes.data.map((row) => [row.id, row.name ?? shortId(row.id)]),
        ...entityRes.data.map((row) => [row.id, row.entityName ?? shortId(row.id)])]));
      setMerchantNames(Object.fromEntries(merchantRes.data.map((row) => [row.id, row.merchantName ?? shortId(row.id)])));
      setMerchants(merchantRes);
      setProjects(projectRes);
      setPartnerOrgs(partnerRes.data);
    },
    { onError: setGlobalError, fallbackMessage: "账号数据读取失败", onStart: () => setGlobalError(null) },
  );

  // 605-R1（rules-decided 第 36 条；PGM:666）：非最高权限套含须审批权限的模板必被拒，弹窗里预先变灰并标出中文名；最高权限照旧直接套（rules-decided 第 3 条）。
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const approvalNames = (template: PermissionTemplateRow) => (isMaster ? [] : approvalNamesIn(template, permissionDictionary));
  const blockedTemplates = templates.filter((template) => approvalNames(template).length > 0);
  const selectedTemplate = templates.find((template) => template.id === selectedTemplateId);
  // 606-R1（规矩 55）：选外审模板（含直接复制件）时弹窗一并填可查看数据起止日期。
  const needsWindow = accountType === "outsourced_vendor" && isAuditTemplate(selectedTemplate);

  // 公司员工的归属是公司编号，不在综合体清单里；后端只准他在本人组织下建外部协作账号，另列一项。
  const ownCompanyId = projects.data.some((row) => row.id === user.organizationId) || user.organizationId === PLATFORM_COMPANY ? null : user.organizationId;

  // 员工注册由商户代交，后端必须有商户；公司员工走员工 App 自助注册。外部协作账号可以不挂商户。
  function ownershipError() {
    if (!organizationId) return "所属组织不能为空，用于数据范围和留痕。";
    return accountType !== "outsourced_vendor" && !merchantId ? "请选择所属商户。" : null;
  }

  function validateForm() {
    if (!username.trim()) {
      setFormError("员工账号不能为空。");
      return false;
    }
    if (accountType === "outsourced_vendor" && !password.trim()) {
      setFormError("初始密码不能为空；后台手动建号必须能完成登录闭环。 ");
      return false;
    }
    const ownership = ownershipError();
    if (ownership) {
      setFormError(ownership);
      return false;
    }
    setFormError("");
    return true;
  }

  async function createUser() {
    if (!validateForm()) return;
    setGlobalError(null);
    setSubmitting(true);
    try {
      if (accountType !== "outsourced_vendor") {
        const registration = await api.post<{ id: string }>("/api/v1/staff/registrations", {
          name: username.trim(),
          phone: staffPhone.replace(/[\s-]/g, ""),
          projectId: organizationId.trim(),
          merchantId: merchantId.trim() || undefined,
        });
        setActionResult(`员工注册申请已提交：${registration.id}。在员工档案中完成公司审批后生成账号，员工用这个手机号登录，并自动获得员工自助权限。`);
        setUsername("");
        setStaffPhone("");
        setCreateOpen(false);
        return;
      }
      const created = await api.post<AccessUserRow>("/api/v1/access/users", {
        username: username.trim(),
        password: password.trim(),
        accountType,
        status,
        organizationId: organizationId.trim(),
        merchantId: merchantId.trim() || undefined,
        consentReference: consentReference.trim() || undefined,
        evidenceAttachmentIds: evidenceAttachmentIds.split(/[,，\n]/).map((item) => item.trim()).filter(Boolean),
        operatorNote: "后台手动录入工作人员",
      });
      // M038-012：账号已落库后套模板被拒不算整笔失败——账号照常入表、关弹窗，提示写清「账号已创建；套用权限模板失败」。
      // 606-R1（规矩 55）：选外审模板时依次建号、划定数据时段、套模板，每步写清成败，前一步失败后一步不做并写明；提示写模板中文名（PGM:287）。
      const outcome = ["账号已创建"];
      let failure = "";
      const templateName = selectedTemplate ? `「${templateLabel(selectedTemplate)}」` : "";
      if (needsWindow) {
        try {
          const saved = await api.put<AuditDataWindowRow>(`/api/v1/access/users/${encodeURIComponent(created.id)}/audit-data-window`, {
            dataFrom: newWindowFrom,
            dataTo: newWindowTo,
          });
          setAuditWindows((current) => ({ ...current, [saved.userId]: saved }));
          outcome.push(`数据时段已划定（${saved.dataFrom}～${saved.dataTo}）`);
        } catch (windowFailure) {
          failure = windowFailure instanceof Error ? windowFailure.message : "划定数据时段失败";
          outcome.push(`划定数据时段失败：${failure}`, `未套用权限模板${templateName}`);
        }
      }
      if (selectedTemplate && !failure) {
        try {
          await api.post(`/api/v1/access/permission-templates/${encodeURIComponent(selectedTemplate.id)}/apply`, {
            targetUserIds: [created.id],
            mode: "append",
          });
          outcome.push(`已应用权限模板${templateName}`);
        } catch (applyFailure) {
          failure = applyFailure instanceof Error ? applyFailure.message : "套用权限模板失败";
          outcome.push(`套用权限模板${templateName}失败：${failure}`);
        }
      }
      const enriched = { ...created, organizationId: organizationId.trim(), merchantId: merchantId.trim() || created.merchantId, status, accountType };
      setRows((current) => [...current, enriched]);
      if (failure) setGlobalError(failure);
      setActionResult(`${selectedTemplate && !failure ? "创建员工并赋权" : "创建员工"}：${created.username}（${formatBusinessStatus(accountType)}）${selectedTemplate ? `，${outcome.join("；")}` : ""}`);
      setUsername("");
      setPassword("");
      setConsentReference("");
      setEvidenceAttachmentIds("");
      setNewWindowFrom("");
      setNewWindowTo("");
      setCreateOpen(false);
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "创建员工失败";
      setFormError(message);
      setGlobalError(message);
      setActionResult(`${selectedTemplateId ? "创建员工并赋权" : "创建员工"}失败：${message}`);
    } finally {
      setSubmitting(false);
    }
  }

  // 下钻定位：从工单/巡检页点处理人（?focus=员工账号id）→ 高亮并滚动其行；无 focus 时行为不变。
  React.useEffect(() => {
    if (!focusObjectId || rows.length === 0) return;
    if (!rows.some((row) => row.id === focusObjectId)) return;
    const el = typeof document !== "undefined" ? document.querySelector(`[data-testid="access-user-row-${focusObjectId}"]`) : null;
    if (el && typeof (el as HTMLElement).scrollIntoView === "function") {
      (el as HTMLElement).scrollIntoView({ block: "center" });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [focusObjectId, rows.length]);

  function orgDisplay(id?: string | null) {
    return id ? (orgNames[id] ?? id) : "—";
  }
  function merchantDisplay(id?: string | null) {
    return id ? (merchantNames[id] ?? id) : "—";
  }
  function windowDisplay(userId: string) {
    if (auditWindowNotice) return "读取失败"; // 读取失败时不当作未划定
    const entry = auditWindows[userId];
    return entry ? `${entry.dataFrom}～${entry.dataTo}` : "-";
  }

  function openUserDetail(row: AccessUserRow) {
    setDetail({
      title: `员工账号 · ${accountText(row)}`,
      fields: [
        { label: "员工账号", value: accountText(row) },
        { label: "账号类型", value: formatBusinessStatus(row.accountType) },
        { label: "组织", value: orgDisplay(row.organizationId) },
        { label: "商户", value: merchantDisplay(row.merchantId) },
        { label: "状态", value: formatBusinessStatus(row.status ?? "active") },
        { label: "外审数据时段", value: windowDisplay(row.id) },
        { label: "开通方式", value: row.createdVia ? createdViaLabel(row.createdVia) : "—" },
        { label: "授权凭据", value: row.consentReference ?? "—" },
        { label: "证据附件", value: row.evidenceAttachmentIds?.length ? row.evidenceAttachmentIds.join("、") : "—" },
      ],
    });
  }

  async function bindPartnerOrg() {
    if (!bindUserId || !bindOrgId) {
      setFormError("请选择账号与外部协作机构。");
      return;
    }
    setFormError("");
    setBindBusy(true);
    try {
      await api.post(`/api/v1/partner/orgs/${encodeURIComponent(bindOrgId)}/bind-user`, {
        idempotency_key: crypto.randomUUID(),
        user_id: bindUserId,
      });
      setActionResult(`已绑定外部协作机构：账号 ${accountTextById(rows, bindUserId)}，机构 ${partnerOrgs.find((org) => org.id === bindOrgId)?.orgName ?? bindOrgId}`);
      setBindUserId("");
      setBindOrgId("");
    } catch (bindError) {
      setFormError(bindError instanceof Error ? bindError.message : "绑定失败");
    } finally {
      setBindBusy(false);
    }
  }

  // 2026-07-18 收尾：解绑机构（绑定的逆操作）；后端校验该账号当前绑的就是所选机构。
  async function unbindPartnerOrg() {
    if (!bindUserId || !bindOrgId) {
      setFormError("请选择账号与外部协作机构。");
      return;
    }
    setFormError("");
    setBindBusy(true);
    try {
      await api.post(`/api/v1/partner/orgs/${encodeURIComponent(bindOrgId)}/unbind-user`, {
        idempotency_key: crypto.randomUUID(),
        user_id: bindUserId,
      });
      setActionResult(`已解绑外部协作机构：账号 ${accountTextById(rows, bindUserId)}，机构 ${partnerOrgs.find((org) => org.id === bindOrgId)?.orgName ?? bindOrgId}`);
      setBindUserId("");
      setBindOrgId("");
    } catch (unbindError) {
      setFormError(unbindError instanceof Error ? unbindError.message : "解绑失败");
    } finally {
      setBindBusy(false);
    }
  }

  async function saveAuditDataWindow() {
    if (!windowUserId || !windowFrom || !windowTo) {
      setFormError("请选择外部人员或员工账号并填写数据起止日期。");
      return;
    }
    setFormError("");
    setWindowBusy(true);
    try {
      const saved = await api.put<AuditDataWindowRow>(`/api/v1/access/users/${encodeURIComponent(windowUserId)}/audit-data-window`, {
        dataFrom: windowFrom,
        dataTo: windowTo,
      });
      setAuditWindows((current) => ({ ...current, [saved.userId]: saved }));
      setActionResult(`已划定外审数据时段：${accountTextById(rows, saved.userId)}，${saved.dataFrom}～${saved.dataTo}`);
    } catch (windowError) {
      setFormError(windowError instanceof Error ? windowError.message : "划定外审数据时段失败");
    } finally {
      setWindowBusy(false);
    }
  }

  async function submitPasswordReset(target: AccessUserRow) {
    setResetError("");
    setResetBusy(true);
    try {
      await api.post(`/api/v1/access/users/${encodeURIComponent(target.id)}/password-reset`, { newPassword: resetPassword });
      setActionResult(`已重置密码：${accountText(target)}。该账号已在所有设备上退出，请把新密码告诉本人，由本人登录后在右上角修改。`);
      setResetTarget(null);
    } catch (resetFailure) {
      setResetError(resetFailure instanceof Error ? resetFailure.message : "重置密码失败");
    } finally {
      setResetBusy(false);
    }
  }

  // 第五批（人事域）KPI 接线：在职员工数=员工类启用账号计数（余额，平台口径），端点失败/无权回退「—」并隐藏入口。
  const headcountKpi = useMetricKpiValue(api, "staff.active_headcount", {});

  return (
    <section data-testid="access-users-page">
      <AdminPageHeader title="员工账号" description="管理员工账号、岗位角色和企业微信同步结果；禁用、手动录入和分配权限模板必须留痕。" />
      <div className="admin-kpi-grid" data-testid="access-users-summary">
        <div className="admin-kpi-card"><span>在职员工数</span><strong className="admin-kpi-value--text" data-testid="access-users-kpi-headcount">{headcountKpi.status === "ready" && headcountKpi.value !== null ? headcountKpi.value : "—"}</strong><small>平台口径·员工类启用账号{headcountKpi.status === "ready" ? <MetricDetailLink navigateTo={navigateTo} metric="staff.active_headcount" testid="access-users-metric-detail-headcount" /> : null}</small></div>
      </div>
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        {/* 引导式流程一期：内联填表收起为主按钮，点击弹出分步引导（GuidedFlowModal）。 */}
        <div className="admin-form-row">
          <PermissionButton permissionsState={effectivePermissions} permissions={["access.user.manage"]} data-testid="access-user-create-open" onClick={() => { setFormError(""); setCreateOpen(true); }}>＋ 新建员工账号</PermissionButton>
        </div>
        {templateNotice ? <div className="admin-state" data-testid="access-user-template-degraded">权限模板{templateNotice}，创建账号时暂无法套用模板</div> : null}
        {formError ? <div data-testid="access-users-error" className="admin-inline-error">{formError}</div> : null}
        <div className="admin-inline-form" data-testid="access-partner-org-bind">
          <h3>账号绑定外部协作机构</h3>
          <p className="admin-preview">外包/审计等机构的顶层账号须绑定所属机构后,外包工作台才能按机构过滤其工单/巡检数据;换机构=重新绑定覆盖。</p>
          <select aria-label="选择账号" data-testid="partner-bind-user" value={bindUserId} onChange={(event) => setBindUserId(event.target.value)}>
            <option value="">选择账号</option>
            {rows.filter((u) => u.accountType === "outsourced_vendor").map((u) => (<option key={u.id} value={u.id}>{accountText(u)}</option>))}
          </select>
          <select aria-label="选择外部协作机构" data-testid="partner-bind-org" value={bindOrgId} onChange={(event) => setBindOrgId(event.target.value)}>
            <option value="">选择机构</option>
            {partnerOrgs.filter((o) => o.status === "active").map((o) => (<option key={o.id} value={o.id}>{o.orgName ?? o.id}</option>))}
          </select>
          <PermissionButton permissionsState={effectivePermissions} permissions={["partner.org.manage"]} data-testid="partner-bind-submit" onClick={() => void bindPartnerOrg()} disabled={bindBusy}>
            绑定机构
          </PermissionButton>
          <PermissionButton permissionsState={effectivePermissions} permissions={["partner.org.manage"]} data-testid="partner-unbind-submit" onClick={() => void unbindPartnerOrg()} disabled={bindBusy}>
            解绑
          </PermissionButton>
          {/* 第十八批 EK 段第 684 条 684-R2：本页读不到该账号现有权限，只提示、不变灰。 */}
          {partnerOrgs.find((o) => o.id === bindOrgId)?.orgCategory === "external_audit" ? <p className="admin-preview">绑定外部审计机构前，须先划定外审数据时段；该账号若有录入、修改类权限，须先收回。</p> : null}
        </div>
        <div className="admin-inline-form" data-testid="access-audit-window">
          <h3>划定外审数据时段</h3>
          <p className="admin-preview">给外部审计、监管开查看权限前先划定；外审账号只看得到这段时间内发生的记录，员工账号挂外审角色、模板或岗位期间生效。</p>
          {/* 第十八批 DK 段第 613 条 613-R2（判-3 选②「全部加时段」）：员工账号挂外审期间同样按时段受限，所以员工账号也能划定；商户账号不能。 */}
          <select aria-label="选择外部人员或员工账号" data-testid="audit-window-user" value={windowUserId} onChange={(event) => setWindowUserId(event.target.value)}>
            <option value="">选择账号</option>
            {rows.filter((u) => u.accountType === "outsourced_vendor" || u.accountType === "staff").map((u) => (<option key={u.id} value={u.id}>{accountText(u)}</option>))}
          </select>
          <label>数据起始日期<input type="date" data-testid="audit-window-from" value={windowFrom} onChange={(event) => setWindowFrom(event.target.value)} /></label>
          <label>数据截止日期<input type="date" data-testid="audit-window-to" value={windowTo} onChange={(event) => setWindowTo(event.target.value)} /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={["access.user.manage"]} data-testid="audit-window-submit" onClick={() => void saveAuditDataWindow()} disabled={windowBusy}>
            划定时段
          </PermissionButton>
        </div>
        {auditWindowNotice ? <div className="admin-state" data-testid="access-user-audit-window-degraded">外审数据时段{auditWindowNotice}</div> : null}
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="access-users-table">
            <thead><tr><th>员工账号</th><th>账号类型</th><th>组织</th><th>商户</th><th>状态</th><th>外审数据时段</th><th>详情</th></tr></thead>
            <tbody>{rows.length === 0 ? (
              <tr><td colSpan={7} className="admin-muted-action">暂无员工账号，可通过上方表单提交注册申请。</td></tr>
            ) : rows.map((row) => (
              <tr key={row.id} data-testid={`access-user-row-${row.id}`}
                className={`admin-row-clickable${row.id === focusObjectId ? " admin-row-selected" : ""}`}
                tabIndex={0}
                onClick={() => openUserDetail(row)}
                onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openUserDetail(row); } }}>
                <td title={row.username}>{accountText(row)}</td>
                <td>{formatBusinessStatus(row.accountType)}</td>
                <td>{row.organizationId ? (orgNames[row.organizationId] ?? <span className="admin-id-cell" title={row.organizationId}>{shortId(row.organizationId)}</span>) : "-"}</td>
                <td>{row.merchantId ? (merchantNames[row.merchantId] ?? <span className="admin-id-cell" title={row.merchantId}>{shortId(row.merchantId)}</span>) : "-"}</td>
                <td>{formatBusinessStatus(row.status ?? "active")}</td>
                <td>{windowDisplay(row.id)}</td>
              <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看员工账号详情" onClick={(event) => { event.stopPropagation(); openUserDetail(row); }}>查看详情</button>
                {/* 最高权限凭 U 盘登录、没有密码。整行可点可回车，按钮的点击与按键不冒泡到行上。 */}
                {row.id === "usr_master_authority" ? null : (
                  <span onClick={(event) => event.stopPropagation()} onKeyDown={(event) => event.stopPropagation()}>
                    <PermissionButton permissionsState={effectivePermissions} permissions={["access.user.manage"]} data-testid={`access-user-reset-${row.id}`} onClick={() => { setResetPassword(""); setResetError(""); setResetTarget(row); }}>重置密码</PermissionButton>
                  </span>
                )}</td></tr>
            ))}</tbody>
          </table>
        </div>
      </AdminDataState>
      <FormModal
        open={resetTarget !== null}
        title={`重置密码：${resetTarget ? accountText(resetTarget) : ""}`}
        description="重置后该账号在所有设备上的登录都会退出，须用新密码重新登录。"
        testId="access-user-reset"
        submitTestId="access-user-reset-submit"
        submitLabel="确认重置"
        submitting={resetBusy}
        error={resetError}
        validate={() => (resetPassword.length < 8 ? "新密码不能少于 8 位。" : null)}
        onSubmit={() => { if (resetTarget) void submitPasswordReset(resetTarget); }}
        onClose={() => setResetTarget(null)}
      >
        <label>新密码（不少于 8 位）<input type="password" autoComplete="new-password" data-testid="access-user-reset-password" value={resetPassword} onChange={(event) => setResetPassword(event.target.value)} /></label>
      </FormModal>
      <GuidedFlowModal
        open={createOpen}
        title="新建员工账号"
        testId="access-user-flow"
        submitTestId="access-user-create"
        submitLabel={accountType === "outsourced_vendor" ? "新建外部协作账号" : "提交员工注册申请"}
        submitting={submitting}
        error={formError}
        onClose={() => setCreateOpen(false)}
        onSubmit={() => void createUser()}
        steps={[
          {
            title: "账号信息",
            description: "员工填写姓名与手机号并提交注册申请；外部协作机构填写登录账号与初始密码。",
            validate: () => {
              if (!username.trim()) return "员工账号不能为空。";
              if (accountType === "outsourced_vendor") return password.trim() ? null : "初始密码不能为空。";
              return /^1[3-9]\d{9}$/.test(staffPhone.replace(/[\s-]/g, "")) ? null : "请填写员工的 11 位手机号，员工用它登录。";
            },
            content: (
              <>
                <label>{accountType === "outsourced_vendor" ? "登录账号" : "员工姓名"}<input data-testid="access-user-name" value={username} onChange={(event) => setUsername(event.target.value)} /></label>
                {accountType === "outsourced_vendor" ? <label>初始密码（不少于 8 位）<input data-testid="access-user-password" type="password" value={password} onChange={(event) => setPassword(event.target.value)} placeholder="首次登录使用" /></label>
                  : <label>手机号（员工用它登录）<input data-testid="access-user-phone" inputMode="tel" value={staffPhone} onChange={(event) => setStaffPhone(event.target.value)} /></label>}
                <label>账号类型<select data-testid="access-user-account-type" value={accountType} onChange={(event) => {
                  setAccountType(event.target.value);
                  if (event.target.value === "staff" && !projects.data.some((row) => row.id === organizationId)) setOrganizationId("");
                }}>
                  <option value="staff">员工注册申请</option>
                  <option value="outsourced_vendor">外部协作机构账号</option>
                </select></label>
              </>
            ),
          },
          {
            title: "归属与授权",
            description: accountType === "outsourced_vendor" ? "指定账号归属的组织/商户，并留存授权凭据。" : "指定员工归属的组织与商户。",
            validate: ownershipError,
            content: (
              <>
                <label>所属组织<select data-testid="access-user-org" value={organizationId} onChange={(event) => setOrganizationId(event.target.value)}>
                  <option value="">请选择综合体</option>
                  {projects.data.map((row) => <option key={row.id} value={row.id}>{row.name ?? shortId(row.id)}</option>)}
                  {accountType === "outsourced_vendor" && ownCompanyId ? <option value={ownCompanyId}>{orgNames[ownCompanyId]}</option> : null}
                  {accountType === "outsourced_vendor" ? <option value={PLATFORM_COMPANY}>平台公司</option> : null}
                </select></label>
                {projects.notice || projects.data.length === 0 ? <p className="admin-preview" data-testid="access-user-org-notice">{projects.notice ? `综合体清单：${projects.notice}` : "没有可选的综合体"}</p> : null}
                <label>所属商户<select data-testid="access-user-merchant" value={merchantId} onChange={(event) => setMerchantId(event.target.value)}>
                  <option value="">{accountType === "outsourced_vendor" ? "不绑定 / 平台账号" : "请选择商户"}</option>
                  {merchants.data.map((row) => <option key={row.id} value={row.id}>{row.merchantName ?? shortId(row.id)}</option>)}
                </select></label>
                {merchants.notice ? <p className="admin-preview" data-testid="access-user-merchant-notice">商户清单：{merchants.notice}</p> : null}
                {accountType === "outsourced_vendor" ? null : <p className="admin-preview">公司员工请在自己手机的员工 App 里点『公司员工自助注册』</p>}
                {accountType === "outsourced_vendor" ? <>
                <label>授权凭据<input data-testid="access-user-consent" value={consentReference} onChange={(event) => setConsentReference(event.target.value)} placeholder="同意/授权凭据编号（可选）" /></label>
                <label>证据附件<input data-testid="access-user-evidence" value={evidenceAttachmentIds} onChange={(event) => setEvidenceAttachmentIds(event.target.value)} placeholder="附件编号，逗号分隔（可选）" /></label>
                </> : null}
              </>
            ),
          },
          {
            title: "状态与权限",
            description: "员工经对应公司审批后开通账号和员工自助权限，岗位授权在批准后分配。",
            // 606-R1（规矩 55）：外审模板的可查看数据起止日期缺一不可、起日不晚于止日，提交前提示
            validate: () => {
              if (!needsWindow) return null;
              if (!newWindowFrom || !newWindowTo) return "选外部审计模板须填可查看数据起日与止日。";
              return newWindowFrom > newWindowTo ? "可查看数据起日不能晚于止日。" : null;
            },
            content: (
              <>
                {accountType !== "outsourced_vendor" ? <p>注册申请提交后，请在员工档案中完成公司审批；此处不提前生成可用账号或发放权限。</p> : <>
                <label>初始状态<select data-testid="access-user-status" value={status} onChange={(event) => setStatus(event.target.value)}>
                  {["active", "invited", "disabled"].map((value) => <option key={value} value={value}>{formatBusinessStatus(value)}</option>)}
                </select></label>
                <label>权限模板<select data-testid="access-user-template" value={selectedTemplateId} onChange={(event) => setSelectedTemplateId(event.target.value)}>
                  <option value="">暂不赋权</option>
                  {templates.map((template) => {
                    const names = approvalNames(template);
                    return <option key={template.id} value={template.id} disabled={names.length > 0}>{`${templateLabel(template)}${names.length ? `（含须审批权限：${names.join("、")}）` : ""}`}</option>;
                  })}
                </select></label>
                {blockedTemplates.length ? <p className="admin-preview" data-testid="access-user-template-hint">{blockedTemplates.some((template) => isAuditTemplate(template)) ? `${blockedTemplates.filter((template) => isAuditTemplate(template)).map((template) => `「${templateLabel(template)}」`).join("、")}不能在此直接套用：须先建号（暂不赋权）并在本页『划定外审数据时段』；` : ""}标「含须审批权限」的模板不能直接套用：{APPROVAL_ROUTES}</p> : null}
                {needsWindow ? <>
                <label>可查看数据起日<input type="date" data-testid="access-user-window-from" value={newWindowFrom} onChange={(event) => setNewWindowFrom(event.target.value)} /></label>
                <label>可查看数据止日<input type="date" data-testid="access-user-window-to" value={newWindowTo} onChange={(event) => setNewWindowTo(event.target.value)} /></label>
                </> : null}
                </>}
              </>
            ),
          },
        ]}
        summary={[
          { label: "员工账号", value: username },
          { label: "账号类型", value: formatBusinessStatus(accountType) },
          { label: "所属组织", value: orgDisplay(organizationId.trim() || null) },
          { label: "所属商户", value: merchantDisplay(merchantId.trim() || null) },
          { label: "初始状态", value: accountType === "outsourced_vendor" ? formatBusinessStatus(status) : "等待注册审批" },
          { label: "权限模板", value: accountType !== "outsourced_vendor" ? "审批后自动获得员工自助权限" : (selectedTemplate ? templateLabel(selectedTemplate) : "暂不赋权") },
          ...(needsWindow ? [{ label: "可查看数据时段", value: `${newWindowFrom}～${newWindowTo}` }] : []),
          ...(accountType === "outsourced_vendor" ? [
            { label: "授权凭据", value: consentReference.trim() || "未填写" },
            { label: "证据附件", value: evidenceAttachmentIds.trim() || "未填写" },
          ] : []),
        ]}
      />
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </section>
  );
}
