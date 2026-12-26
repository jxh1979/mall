import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AiPrefillReview, type AiPrefillReport } from "../components/AiPrefillReview";
import { groupPermissionsByMenuModule, permissionCode } from "../adminRoutes";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { PermissionButton } from "../security/Can";
import { loadSecondaryIfPermitted, useAdminResource } from "../hooks/useAdminResource";
import { hasPermissions } from "../security/PermissionGate";
import { accountText, accountTextById } from "../format/ids";
import type { AccessUserRow, AdminPageProps, AuditDataWindowRow, PermissionDefinitionRow, PermissionTemplateRow } from "../types";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { RowDetailDrawer, type RowDetailField } from "../components/RowDetailDrawer";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { APPROVAL_ROUTES, approvalNamesIn, editingNamesIn, isAuditTemplate, MASTER_TEMPLATE_EDIT_NOTE } from "./permissionTemplateApproval";
import { groupPrefillRows, PermissionPrefillStart, prefilledCodes } from "./permissionPrefill";

const TEMPLATE_MANAGE_PERMISSION = "access.permission_template.manage";
const TEMPLATE_APPLY_PERMISSION = "access.permission_template.apply";

// 模板类型枚举中文化（base/temporary 不进全局表：base 全局义为“普通会员”会串味，页内小映射）。
// 模板只有两种：基础模板（角色级）与临时模板（M001-F20，操作员 2026-09-25 裁决「合并为同一种」；库内 role / copy 已由 V436 并入）。
const TEMPLATE_TYPE_LABELS: Record<string, string> = { base: "基础模板（角色级）", temporary: "临时模板" };
function templateTypeLabel(type?: string | null) {
  const value = type ?? "base";
  return TEMPLATE_TYPE_LABELS[value] ?? value;
}
// 有效性口径（单次/限时/长期），抽屉与表格共用一处。
function validityLabel(row: PermissionTemplateRow) {
  return row.singleUse ? "单次有效" : row.validUntil ? "限时" : "长期";
}

type Mode = "existing" | "new";

function templatePermissionCodes(row: PermissionTemplateRow | undefined) {
  return row?.permissionCodes ?? row?.permissions ?? [];
}

function displayTemplateName(row: PermissionTemplateRow) {
  return row.templateName ?? row.name ?? row.templateCode ?? row.id;
}

// M038-006：datetime-local 输入框按本地时区解释，这里也按本地时区取年月日时分，「读出→不改→保存」才是同一时刻。
function toDateTimeLocal(value?: string | null) {
  if (!value) return "";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return String(value).slice(0, 16);
  const pad = (part: number) => String(part).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

// M001-F18（控制席 2026-10-02 裁定）：输入框只到分钟，没改动的时间原样回传——带秒的窗口按分钟回填会被截短，
// 生效时间往前截被判为放宽（有人在用时 409），到期时间往前截被判为收窄（给每名在用员工写一条改动不到一分钟的留痕）。
function keepOrIso(input: string, original?: string | null) {
  return original && input === toDateTimeLocal(original) ? original : toIsoOrUndefined(input);
}

function toIsoOrUndefined(value: string) {
  if (!value) return undefined;
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toISOString();
}

function parseTargetUsers(value: string) {
  return value
    .split(/[\n,，;；\s]+/)
    .map((item) => item.trim())
    .filter(Boolean);
}

export function PermissionTemplatesPage({ api, user, setActionResult, setGlobalError, effectivePermissions }: AdminPageProps) {
  const [rows, setRows] = React.useState<PermissionTemplateRow[]>([]);
  const [permissions, setPermissions] = React.useState<PermissionDefinitionRow[]>([]);
  const [users, setUsers] = React.useState<AccessUserRow[]>([]);
  const [auditWindows, setAuditWindows] = React.useState<AuditDataWindowRow[]>([]);
  const [selectedId, setSelectedId] = React.useState("");
  const [mode, setMode] = React.useState<Mode>("existing");
  const [templateName, setTemplateName] = React.useState("");
  const [templateType, setTemplateType] = React.useState("base");
  const [validFrom, setValidFrom] = React.useState("");
  const [validUntil, setValidUntil] = React.useState("");
  const [singleUse, setSingleUse] = React.useState(false);
  const [selectedPermissionCodes, setSelectedPermissionCodes] = React.useState<string[]>([]);
  const [targetUsersText, setTargetUsersText] = React.useState("");
  const [copyName, setCopyName] = React.useState("普通员工01");
  const [formError, setFormError] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  // M038-011：复制、应用与「保存修改」共用提交中态——提交中按钮禁用，连点不发第二笔。
  const exclusiveRef = React.useRef(false);
  async function runExclusive(action: () => Promise<void>) {
    if (exclusiveRef.current) return;
    exclusiveRef.current = true;
    setSubmitting(true);
    try {
      await action();
    } finally {
      exclusiveRef.current = false;
      setSubmitting(false);
    }
  }
  // 引导式流程 phase-11：新建权限模板收起为主按钮 + 分步引导弹窗（选权限网格作为其中一步）。
  // 独立 state：与内联「选中编辑」表单完全隔离，避免选中行的 useEffect 回填污染新建字段。
  const [createOpen, setCreateOpen] = React.useState(false);
  const [createError, setCreateError] = React.useState("");
  const [createSaving, setCreateSaving] = React.useState(false);
  const [newName, setNewName] = React.useState("");
  const [newType, setNewType] = React.useState("base");
  const [newValidFrom, setNewValidFrom] = React.useState("");
  const [newValidUntil, setNewValidUntil] = React.useState("");
  const [newSingleUse, setNewSingleUse] = React.useState(false);
  const [newPermissionCodes, setNewPermissionCodes] = React.useState<string[]>([]);
  // 第 888 条 888-R5：AI 预填填到表单后，保存成功要回报的那一批；换模板、表单重读、开关新建弹窗就丢掉，免得把别的保存记到它上面。
  const editReport = React.useRef<AiPrefillReport | null>(null);
  const newReport = React.useRef<AiPrefillReport | null>(null);
  // 行明细抽屉：模板表整行可点 → 该模板完整字段（类型/状态/有效性中文·权限点列全）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);

  const selected = mode === "existing" ? rows.find((row) => row.id === selectedId) : undefined;
  // 第十八批 DK 段第 605 条 605-R1（rules-decided 第 36 条；PGM:666）：非最高权限套含须审批权限的模板必被拒，「应用模板」预先变灰并写明该走哪条路；
  // 最高权限照旧直接套（rules-decided 第 3 条）。读不到权限字典（没有 access.permission.view）时保持点了才提示。
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const approvalNames = isMaster ? [] : approvalNamesIn(selected, permissions);
  // 第十八批 EK 段第 684 条 684-R2（rules-decided 第 36 条；PGM:682 外审只能查看）：所填目标里有外审账号而模板含修改类权限的必被拒，最高权限同样变灰。
  const targetIds = parseTargetUsers(targetUsersText);
  const auditTargets = auditWindows.filter((row) => row.externalAudit && targetIds.includes(row.userId))
    .map((row) => accountTextById(users, row.userId));
  const auditBlocked = auditTargets.length ? editingNamesIn(selected, permissions) : [];

  const canUserView = hasPermissions(effectivePermissions, ["access.user.view"]);
  const { loading, error, reload } = useAdminResource(
    async () => {
      // 跨域副资源不请求（根因修）：权限清单需 access.permission.view、用户清单需 access.user.view，本页 gate 仅 access.permission_template.view——
      // 缺权限角色 403 会 reject 整个 Promise.all 致整页白屏；缺权限则不请求、对应下拉降级为空（模板主表照常）。
      const canPermissionView = hasPermissions(effectivePermissions, ["access.permission.view"]);
      const [templateRows, permissionRows, userRows, windows] = await Promise.all([
        api.get<PermissionTemplateRow[]>("/api/v1/access/permission-templates"),
        canPermissionView ? api.get<PermissionDefinitionRow[]>("/api/v1/access/permissions") : Promise.resolve([] as PermissionDefinitionRow[]),
        canUserView ? api.get<AccessUserRow[]>("/api/v1/access/users") : Promise.resolve([] as AccessUserRow[]),
        loadSecondaryIfPermitted(canUserView, () => api.get<AuditDataWindowRow[]>("/api/v1/access/audit-data-windows"), [] as AuditDataWindowRow[]),
      ]);
      setRows(templateRows);
      setPermissions(permissionRows.filter((item) => permissionCode(item)));
      setUsers(userRows);
      setAuditWindows(windows.data);
      setSelectedId((current) => current || templateRows[0]?.id || "");
    },
    { onError: setGlobalError, fallbackMessage: "权限模板读取失败", onStart: () => setGlobalError(null) },
  );

  React.useEffect(() => {
    if (mode === "new") return;
    const next = rows.find((row) => row.id === selectedId) ?? rows[0];
    if (!next) return;
    if (next.id !== selectedId) setSelectedId(next.id);
    setTemplateName(displayTemplateName(next));
    setTemplateType(next.templateType ?? "base");
    setValidFrom(toDateTimeLocal(next.validFrom));
    setValidUntil(toDateTimeLocal(next.validUntil));
    setSingleUse(Boolean(next.singleUse));
    setSelectedPermissionCodes(templatePermissionCodes(next));
    setCopyName(`${displayTemplateName(next)}01`);
    editReport.current = null;
  }, [mode, rows, selectedId]);

  // 权限分组与左侧菜单对应（分组逻辑与访问治理工作台新建角色共用，见 adminRoutes）。
  const groupedPermissions = React.useMemo(() => groupPermissionsByMenuModule(permissions), [permissions]);
  const groupPrefilled = React.useMemo(() => groupPrefillRows(permissions), [permissions]);

  // 引导式「新建权限模板」入口：重置独立新建 state 并打开弹窗（不触碰内联编辑表单/选中态）。
  function openCreateTemplate() {
    setNewName("");
    setNewType("base");
    setNewValidFrom("");
    setNewValidUntil("");
    setNewSingleUse(false);
    setNewPermissionCodes([]);
    setCreateError("");
    newReport.current = null;
    setCreateOpen(true);
  }

  function toggleNewPermission(code: string, checked: boolean) {
    setNewPermissionCodes((current) => {
      const set = new Set(current);
      if (checked) set.add(code);
      else set.delete(code);
      return [...set].sort();
    });
  }

  function togglePermission(code: string, checked: boolean) {
    setSelectedPermissionCodes((current) => {
      const set = new Set(current);
      if (checked) set.add(code);
      else set.delete(code);
      return [...set].sort();
    });
  }

  function validateNewTemplate() {
    if (!newName.trim()) return "模板名称不能为空。";
    if (newPermissionCodes.length === 0) return "至少选择一个权限点。";
    if (newType === "temporary" && !newValidUntil) return "临时模板必须设置有效截止时间。";
    return null;
  }

  // 提交在确认步触发；校验失败/接口失败弹窗留开显错（createError），成功才关。原接口/请求体/校验保留（POST 集合路径）。
  async function createTemplate() {
    const message = validateNewTemplate();
    if (message) { setCreateError(message); return; }
    setCreateSaving(true);
    setCreateError("");
    setGlobalError(null);
    try {
      const body = {
        templateName: newName.trim(),
        templateType: newType,
        permissionCodes: newPermissionCodes,
        dataScope: "project",
        validFrom: toIsoOrUndefined(newValidFrom),
        validUntil: toIsoOrUndefined(newValidUntil),
        singleUse: newSingleUse,
        operatorNote: newType === "temporary" ? "后台权限模板临时授权配置" : "后台权限模板配置",
      };
      const saved = await api.post<PermissionTemplateRow>("/api/v1/access/permission-templates", body);
      const unreported = await newReport.current?.(saved.id);
      setActionResult(`保存权限模板：${saved.id}，${newPermissionCodes.length} 个权限点${newSingleUse ? "，单次有效" : ""}${unreported ? `；${unreported}` : ""}`);
      // 新建成功后选中该模板，方便随后复制/应用（复制/应用动作依赖选中态）。
      setMode("existing");
      setSelectedId(saved.id);
      setCreateOpen(false);
      await reload();
    } catch (actionError) {
      const message2 = actionError instanceof Error ? actionError.message : "保存权限模板失败";
      setCreateError(message2);
      setGlobalError(message2);
      setActionResult(`保存权限模板失败：${message2}`);
    } finally {
      setCreateSaving(false);
    }
  }

  function validateTemplateForm() {
    if (!templateName.trim()) {
      setFormError("模板名称不能为空。");
      return false;
    }
    if (selectedPermissionCodes.length === 0) {
      setFormError("至少选择一个权限点。");
      return false;
    }
    if (templateType === "temporary" && !validUntil) {
      setFormError("临时模板必须设置有效截止时间。");
      return false;
    }
    setFormError("");
    return true;
  }

  // 内联「选中编辑」保存：仅更新已选中的既有模板（PUT）；新建走引导弹窗 createTemplate。
  async function saveTemplate() {
    if (!selected?.id) {
      setFormError("请先在表格中选择要编辑的模板；新建请点「＋ 新建权限模板」。");
      return;
    }
    if (!validateTemplateForm()) return;
    setSubmitting(true);
    setGlobalError(null);
    try {
      const body = {
        templateName: templateName.trim(),
        templateType,
        permissionCodes: selectedPermissionCodes,
        // M001-F25：修改不发数据范围，保留的权限码沿用原条目范围（条目范围不一的在用模板也能收窄）
        validFrom: keepOrIso(validFrom, selected.validFrom),
        validUntil: keepOrIso(validUntil, selected.validUntil),
        singleUse,
        operatorNote: templateType === "temporary" ? "后台权限模板临时授权配置" : "后台权限模板配置",
      };
      const saved = await api.put<PermissionTemplateRow>(`/api/v1/access/permission-templates/${encodeURIComponent(selected.id)}`, body);
      const unreported = await editReport.current?.(saved.id);
      setActionResult(`保存权限模板：${saved.id}，${selectedPermissionCodes.length} 个权限点${singleUse ? "，单次有效" : ""}${unreported ? `；${unreported}` : ""}`);
      setMode("existing");
      setSelectedId(saved.id);
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "保存权限模板失败";
      setFormError(message);
      setGlobalError(message);
      setActionResult(`保存权限模板失败：${message}`);
    } finally {
      setSubmitting(false);
    }
  }

  async function copyTemplate() {
    if (!selected?.id) {
      setFormError("请先在表格中选择基础模板。");
      return;
    }
    if (!copyName.trim()) {
      setFormError("复制模板名称不能为空。");
      return;
    }
    setFormError("");
    setGlobalError(null);
    try {
      const copied = await api.post<PermissionTemplateRow>(`/api/v1/access/permission-templates/${encodeURIComponent(selected.id)}/copy`, {
        // M001-F19：复制出的是新模板，只给名称；类型、权限、有效期与单次限制都沿用源模板（后端未填项沿用源模板）。
        templateName: copyName.trim(),
        operatorNote: "后台复制权限模板",
      });
      setActionResult(`复制模板：${selected.id} → ${copied.id}`);
      setMode("existing");
      setSelectedId(copied.id);
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "复制模板失败";
      setFormError(message);
      setGlobalError(message);
    }
  }

  function validateApply() {
    if (!selected?.id) {
      setFormError("请先在表格中选择要应用的模板。");
      return false;
    }
    if (parseTargetUsers(targetUsersText).length === 0) {
      setFormError("至少选择一名目标员工。");
      return false;
    }
    setFormError("");
    return true;
  }

  async function applyTemplate() {
    if (!validateApply() || !selected?.id) return;
    setGlobalError(null);
    try {
      await api.post(`/api/v1/access/permission-templates/${encodeURIComponent(selected.id)}/apply`, {
        targetUserIds: parseTargetUsers(targetUsersText),
        mode: singleUse ? "single_use" : "append",
      });
      setActionResult(`${singleUse ? "单次有效临时模板已应用" : "模板已应用"}：${selected.templateName ?? selected.id}，目标账号 ${targetIds.map((id) => accountTextById(users, id)).join("、")}`);
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "应用模板失败";
      setFormError(message);
      setGlobalError(message);
      setActionResult(`应用权限模板失败：${message}`);
    }
  }

  function openTemplateDetail(row: PermissionTemplateRow) {
    const codes = templatePermissionCodes(row);
    setDetail({
      title: `权限模板 · ${displayTemplateName(row)}`,
      fields: [
        { label: "模板名称", value: displayTemplateName(row) },
        { label: "类型", value: templateTypeLabel(row.templateType) },
        { label: "状态", value: formatBusinessStatus(row.status) },
        { label: "有效性", value: validityLabel(row) },
        { label: "权限数", value: codes.length || "—" },
        { label: "权限点", value: codes.length ? codes.join("、") : "—" },
      ],
    });
  }

  return (
    <section data-testid="permission-templates-page">
      <AdminPageHeader title="权限模板" description="支持基础模板（角色级）、临时模板、时效和单次有效；复制出的是新模板，不影响原模板。" />
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        <div className="admin-form-row" data-testid="permission-template-create-row">
          <PermissionButton
            permissionsState={effectivePermissions}
            permissions={[TEMPLATE_MANAGE_PERMISSION]}
            data-testid="permission-template-create-open"
            onClick={openCreateTemplate}
          >＋ 新建权限模板</PermissionButton>
          <span className="admin-muted-action">下方为「选中编辑」既有模板与复制/应用；新建请用此按钮。</span>
        </div>
        <div data-testid="permission-template-ai-new">
          <AiPrefillReview api={api} effectivePermissions={effectivePermissions} permissions={[TEMPLATE_MANAGE_PERMISSION]} scene="permission_codes"
            target="template:new" noTargetHint="" label="AI 预填新模板" group={groupPrefilled}
            start={(create, busy) => <PermissionPrefillStart name="" busy={busy} create={create} />}
            fillForm={(filled, input, report) => {
              openCreateTemplate();
              setNewName(input.positionName ?? "");
              setNewPermissionCodes(prefilledCodes([], filled));
              newReport.current = report;
            }} />
        </div>
        {/* 选中编辑既有模板（走 PUT）：字段 testid 加 -edit- 前缀，与引导弹窗内的新建字段区隔，避免同名撞号。 */}
        <div className="admin-form-row admin-permission-template-form">
          <label>模板名称
            <input data-testid="permission-template-edit-name" value={templateName} onChange={(event) => setTemplateName(event.target.value)} placeholder="例如：普通员工01" />
          </label>
          <label>模板类型
            <select data-testid="permission-template-edit-type" value={templateType} onChange={(event) => setTemplateType(event.target.value)}>
              <option value="base">基础模板（角色级）</option>
              <option value="temporary">临时模板</option>
            </select>
          </label>
          <label>生效时间
            <input data-testid="permission-template-edit-valid-from" type="datetime-local" value={validFrom} onChange={(event) => setValidFrom(event.target.value)} />
          </label>
          <label>截止时间
            <input data-testid="permission-template-edit-valid-until" type="datetime-local" value={validUntil} onChange={(event) => setValidUntil(event.target.value)} />
          </label>
          <label className="admin-checkbox"><input data-testid="permission-template-edit-single-use" type="checkbox" checked={singleUse} onChange={(event) => setSingleUse(event.target.checked)} /> 单次有效</label>
          <PermissionButton
            permissionsState={effectivePermissions}
            permissions={[TEMPLATE_MANAGE_PERMISSION]}
            disabled={submitting || !selected?.id}
            onClick={() => void saveTemplate()}
            data-testid="permission-template-update"
          >
            保存修改
          </PermissionButton>
          <span data-testid="permission-template-selected-count" className="admin-muted-action">已选 {selectedPermissionCodes.length} 个权限</span>
          {isMaster ? <span className="admin-muted-action">{MASTER_TEMPLATE_EDIT_NOTE}</span> : null}
        </div>
        <div data-testid="permission-template-ai-edit">
          <AiPrefillReview api={api} effectivePermissions={effectivePermissions} permissions={[TEMPLATE_MANAGE_PERMISSION]} scene="permission_codes"
            target={selected ? `template:${selected.id}` : null} noTargetHint="请先在表格中选择要编辑的模板" label="AI 预填这份模板的权限" group={groupPrefilled}
            start={(create, busy) => <PermissionPrefillStart name={templateName} busy={busy} create={create}
              note={isMaster ? undefined : "须审批的权限不在建议里，请先在高危授权审批里申请。"} />}
            fillForm={(filled, _input, report) => {
              setSelectedPermissionCodes((codes) => prefilledCodes(codes, filled));
              editReport.current = report;
            }} />
        </div>

        <div className="admin-form-row admin-permission-apply-row">
          <label>复制名称
            <input data-testid="permission-template-copy-name" value={copyName} onChange={(event) => setCopyName(event.target.value)} placeholder="复制后的模板名称" />
          </label>
          <PermissionButton
            permissionsState={effectivePermissions}
            permissions={[TEMPLATE_MANAGE_PERMISSION]}
            disabled={submitting || !selected?.id}
            onClick={() => void runExclusive(copyTemplate)}
            data-testid="permission-template-copy"
          >
            复制模板
          </PermissionButton>
          {/* 没有账号查看权限的读不到清单，照旧填编号。 */}
          <label>{canUserView ? "目标员工（按住 Ctrl 可多选）" : "目标员工编号"}
            {canUserView ? (
              <select multiple data-testid="permission-template-target-users" value={targetIds} onChange={(event) => setTargetUsersText(Array.from(event.target.selectedOptions, (option) => option.value).join(","))}>
                {users.map((row) => <option key={row.id} value={row.id}>{accountText(row)}</option>)}
              </select>
            ) : <input data-testid="permission-template-target-users" value={targetUsersText} onChange={(event) => setTargetUsersText(event.target.value)} placeholder="多个用逗号分隔" />}
          </label>
          <HighRiskConfirm
            label="应用模板"
            impact="将把选中模板的权限项应用到目标账号并落库；单次有效模式会影响目标账号实际可操作范围。"
            disabled={submitting || !selected?.id || approvalNames.length > 0 || auditBlocked.length > 0}
            precheck={validateApply}
            onConfirm={() => void runExclusive(applyTemplate)}
            permissionsState={effectivePermissions}
            permissions={[TEMPLATE_APPLY_PERMISSION]}
            data-testid="permission-template-apply"
          />
        </div>

        {approvalNames.length ? (
          <div className="admin-state" data-testid="permission-template-apply-approval-hint">
            {isAuditTemplate(selected) ? "外审账号须先在员工账号页『划定外审数据时段』；" : ""}该模板含须审批的权限（{approvalNames.join("、")}），不能直接套用：{APPROVAL_ROUTES}
          </div>
        ) : null}
        {auditBlocked.length ? (
          <div className="admin-state" data-testid="permission-template-apply-audit-hint">外审账号只能查看，不能授以下权限：{auditTargets.join("、")}（{auditBlocked.join("、")}）。</div>
        ) : null}
        {formError ? <div className="admin-inline-error" data-testid="permission-templates-error">{formError}</div> : null}

        <div className="admin-permission-grid" data-testid="permission-template-permission-grid">
          {groupedPermissions.map(([moduleName, items]) => (
            <fieldset key={moduleName} className="admin-permission-domain">
              <legend>{moduleName}</legend>
              {items.map((item) => {
                const code = permissionCode(item);
                return (
                  <label key={code} className="admin-permission-option">
                    <input
                      data-testid={`permission-code-${code}`}
                      type="checkbox"
                      checked={selectedPermissionCodes.includes(code)}
                      onChange={(event) => togglePermission(code, event.target.checked)}
                    />
                    <span>{code}</span>
                    <small>{item.permissionName ?? item.name ?? item.riskLevel ?? "权限点"}</small>
                  </label>
                );
              })}
            </fieldset>
          ))}
        </div>

        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="permission-templates-table">
            <thead><tr><th>选择</th><th>模板名称</th><th>类型</th><th>状态</th><th>有效性</th><th>权限数</th><th>详情</th></tr></thead>
            <tbody>{rows.length === 0 ? (
              <tr><td colSpan={7} className="admin-muted-action">暂无权限模板，可先新建基础模板或临时模板。</td></tr>
            ) : rows.map((row) => (
              <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`permission-template-row-${row.id}`} onClick={() => openTemplateDetail(row)} onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openTemplateDetail(row); } }}>
                <td onClick={(event) => event.stopPropagation()}><input type="radio" aria-label={`选择此权限模板 ${row.id}`} data-testid={`permission-template-select-${row.id}`} checked={mode === "existing" && selectedId === row.id} onChange={() => { setMode("existing"); setSelectedId(row.id); }} /></td>
                <td>{displayTemplateName(row)}</td>
                <td>{templateTypeLabel(row.templateType)}</td>
                <td>{formatBusinessStatus(row.status)}</td>
                <td>{validityLabel(row)}</td>
                <td>{templatePermissionCodes(row).length || "-"}</td>
              <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看权限模板详情" onClick={(event) => { event.stopPropagation(); openTemplateDetail(row); }}>查看详情</button></td></tr>
            ))}</tbody>
          </table>
        </div>
      </AdminDataState>
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
      <GuidedFlowModal
        open={createOpen}
        title="新建权限模板"
        testId="permission-template-create-guided"
        submitTestId="permission-template-save"
        submitLabel="保存模板"
        submitting={createSaving}
        error={createError || undefined}
        onClose={() => { newReport.current = null; setCreateOpen(false); }}
        onSubmit={() => void createTemplate()}
        steps={[
          {
            title: "模板信息",
            description: "模板名称必填；临时模板须设置有效截止时间；单次有效模板应用后一次即失效。",
            validate: () => {
              if (!newName.trim()) return "模板名称不能为空。";
              if (newType === "temporary" && !newValidUntil) return "临时模板必须设置有效截止时间。";
              return null;
            },
            content: (
              <>
                <label>模板名称<input data-testid="permission-template-name" value={newName} onChange={(event) => setNewName(event.target.value)} placeholder="例如：普通员工01" /></label>
                <label>模板类型
                  <select data-testid="permission-template-type" value={newType} onChange={(event) => setNewType(event.target.value)}>
                    <option value="base">基础模板（角色级）</option>
                    <option value="temporary">临时模板</option>
                  </select>
                </label>
                <label>生效时间<input data-testid="permission-template-valid-from" type="datetime-local" value={newValidFrom} onChange={(event) => setNewValidFrom(event.target.value)} /></label>
                <label>截止时间<input data-testid="permission-template-valid-until" type="datetime-local" value={newValidUntil} onChange={(event) => setNewValidUntil(event.target.value)} /></label>
                <label className="admin-checkbox"><input data-testid="permission-template-single-use" type="checkbox" checked={newSingleUse} onChange={(event) => setNewSingleUse(event.target.checked)} /> 单次有效</label>
              </>
            ),
          },
          {
            title: "选择权限",
            description: "按左侧菜单分组勾选权限点，至少选择一个。",
            validate: () => (newPermissionCodes.length === 0 ? "至少选择一个权限点。" : null),
            content: (
              <div className="admin-permission-grid" data-testid="permission-template-new-permission-grid">
                {groupedPermissions.map(([moduleName, items]) => (
                  <fieldset key={moduleName} className="admin-permission-domain">
                    <legend>{moduleName}</legend>
                    {items.map((item) => {
                      const code = permissionCode(item);
                      return (
                        <label key={code} className="admin-permission-option">
                          <input
                            data-testid={`permission-template-new-code-${code}`}
                            type="checkbox"
                            checked={newPermissionCodes.includes(code)}
                            onChange={(event) => toggleNewPermission(code, event.target.checked)}
                          />
                          <span>{code}</span>
                          <small>{item.permissionName ?? item.name ?? item.riskLevel ?? "权限点"}</small>
                        </label>
                      );
                    })}
                  </fieldset>
                ))}
              </div>
            ),
          },
        ]}
        summary={[
          { label: "模板名称", value: newName.trim() || "未填写" },
          { label: "类型", value: templateTypeLabel(newType) },
          { label: "生效时间", value: newValidFrom || "—" },
          { label: "截止时间", value: newValidUntil || "—" },
          { label: "单次有效", value: newSingleUse ? "是" : "否" },
          { label: "已选权限", value: newPermissionCodes.length ? `${newPermissionCodes.length} 个：${newPermissionCodes.join("、")}` : "未选择" },
        ]}
      />
    </section>
  );
}
