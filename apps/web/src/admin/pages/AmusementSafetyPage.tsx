import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { usePagedRows, TablePager } from "../components/TablePager";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { useAdminResource } from "../hooks/useAdminResource";
import { useAdminAction } from "../hooks/useAdminAction";
import { useSelectedRow } from "../hooks/useSelectedRow";
import type { AdminPageProps, AmusementSafetyInspectionRow } from "../types";
import { PermissionButton } from "../security/Can";
import { TraceLink } from "../components/TraceLink";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { RowDetailDrawer, cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import { MetricDetailLink, useMetricKpiValue } from "../components/MetricDetailEntry";
import { AmusementInspectionWalkPanel, readInspectionWalk, walkComplete, type InspectionPointsView } from "./AmusementInspectionWalkPanel";
import { AmusementInspectionRulesSection } from "./AmusementInspectionRulesSection";
import { AmusementDeviceLedgerSection } from "./AmusementDeviceLedgerSection";
import { AmusementIncidentSection } from "./AmusementIncidentSection";

const TEXT = {
  title: "安全巡检/事故",
  description: "覆盖游乐项目开放前安全巡检、提交、整改、复检和重开审批；事故、设备故障与游客争议在下方查看、登记、处理、关闭；事故自动暂停后由主管批准恢复营业。",
  loadFailed: "安全巡检数据读取失败",
  actionFailed: "安全巡检操作失败",
  noInspection: "当前没有可操作巡检。",
  createTitleRequired: "创建巡检必须填写检查项说明。",
  walkIncomplete: "还有点位没走完，请先用工作手机按顺序扫码走完全部点位。",
  rectifyNoteRequired: "整改必须填写说明和证据。",
  passEvidenceRequired: "检查通过必须上传证据附件。",
  recheckResultRequired: "请选择复检结论。",
  recheckEvidenceRequired: "复检通过必须上传证据附件。",
  maintenanceExceptionRequired: "检查不通过时必须填写异常说明。",
  evidenceUpload: "现场照片/视频",
  recheckResult: "复检结论",
  total: "巡检总数",
  pendingRectification: "待整改",
  recheckPending: "待复检/审批",
  selected: "选中巡检",
  boundary: "事故、设备故障与游客争议在下方查看、登记、处理、关闭；事故自动暂停后由主管批准恢复营业；高风险整改必须保留附件证据和重开审批留痕。",
  createTitle: "检查项说明",
  rectifyNote: "整改说明",
  create: "创建巡检",
  submit: "提交巡检",
  rectify: "提交整改",
  recheck: "提交复检",
  approveReopen: "审批重开",
  select: "选择",
  inspectionNo: "巡检号",
  project: "项目",
  overall: "整体结果",
  inspectionStatus: "巡检状态",
  rectificationStatus: "整改状态",
  reopenStatus: "重开状态",
  evidenceLabel: "附件证据",
  time: "时间",
  focusClear: "清除筛选，返回全部",
};

// 整体结果口径（本页专有：巡检整体判定，非全局状态码，页内映射）。
const OVERALL_RESULT_LABELS: Record<string, string> = {
  pass: "通过",
  fail: "不通过",
  pending_rectification: "待整改",
};
function overallLabel(row: AmusementSafetyInspectionRow): string {
  const code = row.overallResult ?? row.riskLevel;
  if (!code) return "-";
  return OVERALL_RESULT_LABELS[code] ?? formatBusinessStatus(code);
}

// 整改状态 pending_rectification=待整改 为本页域内码（全局表未含），页内映射后再交全局表兜底。
function rectificationLabel(code: string | null | undefined): string {
  if (!code) return "-";
  return code === "pending_rectification" ? "待整改" : formatBusinessStatus(code);
}

function nextKey(prefix: string) {
  return `${prefix}-${Date.now()}`;
}

type EvidenceFile = { id: string; fileName: string };

// 已上传的真实附件编号；一个都没有就不发该键。
function evidenceIds(files: EvidenceFile[]) {
  return files.length > 0 ? files.map((file) => file.id) : undefined;
}

function evidenceList(row: AmusementSafetyInspectionRow) {
  return (row.evidenceAttachmentIds ?? row.attachmentIds ?? []).join(", ") || "-";
}

// 第十八批 BS 段第 373 条 373-R3：按点位走点建的巡检（检查项带记录时间），明细逐点列结果与记录时间；第十八批 CF 段 404-R2：补录落的点位标「人工补录」。
function pointRecords(row: AmusementSafetyInspectionRow): string {
  return (row.items ?? []).map((item) => `${String(item.itemName ?? "")}：${item.result === "pass" ? "通过" : "不通过"}${item.backfillId ? "（人工补录）" : ""}（${cnDate(String(item.checkedAt ?? ""))}）`).join("；");
}

function displayNo(row: AmusementSafetyInspectionRow) {
  return row.inspectionNo ?? row.id;
}

function makeResult(action: string, request: Record<string, unknown>, result: unknown) {
  return { action, idempotencyKey: request.idempotencyKey, evidenceAttachmentIds: request.evidenceAttachmentIds ?? request.attachmentIds, result };
}

// 待整改子集判定（与 KPI 计数同口径，聚焦时复用同一 predicate）。
function isPendingRectification(row: AmusementSafetyInspectionRow) {
  return ["pending", "rectification_pending", "pending_rectification"].includes(row.rectificationStatus ?? row.overallResult ?? "");
}
// 待复检/审批子集判定。
function isRecheckPending(row: AmusementSafetyInspectionRow) {
  return ["rectification_submitted", "rechecked"].includes(row.rectificationStatus ?? "") || row.reopenStatus === "pending";
}

// KPI 聚焦（照样板，单表页）：?kpi=inspections[&subset=pending_rectification|recheck_pending]。
// 巡检总数卡→全部，待整改/待复检卡→对应子集客户端过滤。选中巡检卡无计数、不可点。
type KpiSubset = "pending_rectification" | "recheck_pending";
type KpiFocus = { subset: KpiSubset | null };

function readKpiFocusFromUrl(): KpiFocus | null {
  if (typeof window === "undefined") return null;
  const params = new URLSearchParams(window.location.search);
  if (params.get("kpi") !== "inspections") return null;
  const subset = params.get("subset");
  return { subset: subset === "pending_rectification" || subset === "recheck_pending" ? subset : null };
}

export function AmusementSafetyPage({ api, setActionResult, setGlobalError, effectivePermissions, navigateTo, focusObjectId }: AdminPageProps) {
  const [rows, setRows] = React.useState<AmusementSafetyInspectionRow[]>([]);
  const { selectedId, setSelectedId, selected } = useSelectedRow(rows);
  const [createTitle, setCreateTitle] = React.useState("开放前护栏检查");
  const [projects, setProjects] = React.useState<Array<{ id: string; projectName?: string }>>([]);
  const [templates, setTemplates] = React.useState<Array<{ id: string; templateName?: string }>>([]);
  const [createForm, setCreateForm] = React.useState({ projectId: "", deviceId: "", templateId: "", overallResult: "pass" });
  const [maintRows, setMaintRows] = React.useState<Array<{ id: string; projectId?: string; deviceId?: string; result?: string; status?: string }>>([]);
  const [maintForm, setMaintForm] = React.useState({ projectId: "", deviceId: "", vendorId: "", engineerName: "", result: "pass", exceptionNote: "" });
  const [rectifyNote, setRectifyNote] = React.useState("");
  // 第十八批 AP 段第 229 条 229-R1（PGM:966「已拍板：所有有过程的业务动作都必须留痕……」；PGM:968「……人工只补原因和证据。……」）：
  // 证据由现场拍照或录像后真实上传、取回附件编号，不再写死；新建弹窗与动作区各一份，换选巡检时清空动作区已传的，免得随下一条提交。
  const [createEvidence, setCreateEvidence] = React.useState<EvidenceFile[]>([]);
  const [actionEvidence, setActionEvidence] = React.useState<EvidenceFile[]>([]);
  const [uploading, setUploading] = React.useState(false);
  React.useEffect(() => setActionEvidence([]), [selected?.id]);
  // 229-R6（PGM:846「……整改后复检、主管确认闭环……」）：复检结论由人选（通过或不通过），不再写死通过。
  const [recheckResult, setRecheckResult] = React.useState("");
  // 行明细抽屉：整行可点 → 该巡检完整字段（结果/状态中文·时间中文·引用可溯源）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);
  // 第十八批 CV 段第 443 条 J443-26（PGM:272「……单据……都必须可点击、可追溯」）：从别的页面带巡检编号下钻来时，打开该巡检明细；
  // 复核修正：同一编号只打开一次（记在 ref 里），动作成功重新加载列表后不再自己弹出。本页内停运与停用记录的链接走 openInspection。
  const openedFocusId = React.useRef<string | undefined>(undefined);
  React.useEffect(() => {
    const row = focusObjectId && focusObjectId !== openedFocusId.current ? rows.find((item) => item.id === focusObjectId) : undefined;
    if (!row) return;
    openedFocusId.current = focusObjectId;
    openInspectionDetail(row);
  }, [focusObjectId, rows]);
  // 引导式流程 phase-4：新建巡检收起为主按钮 + 分步引导弹窗（提交/整改/复检/审批动作表单不变）。
  const [createOpen, setCreateOpen] = React.useState(false);
  // 第十八批 BS 段第 373 条 373-R3、373-R5（BSM:1300「巡检必须按点位顺序完成……未走完全部点位的巡检不成立」）：所选游乐项目配了巡检点位时的
  // 走点进度（工作手机扫码记录，网页只读）；没配点位为 null，表单照旧填检查项。
  const [walk, setWalk] = React.useState<InspectionPointsView | null>(null);
  React.useEffect(() => {
    let alive = true;
    setWalk(null);
    if (createOpen && createForm.projectId) void readInspectionWalk(api, createForm.projectId).then((view) => { if (alive) setWalk(view); });
    return () => { alive = false; };
  }, [api, createOpen, createForm.projectId]);
  const [kpiFocus, setKpiFocus] = React.useState<KpiFocus | null>(readKpiFocusFromUrl);

  React.useEffect(() => {
    const onPopState = () => setKpiFocus(readKpiFocusFromUrl());
    window.addEventListener("popstate", onPopState);
    return () => window.removeEventListener("popstate", onPopState);
  }, []);

  function enterKpiFocus(subset: KpiSubset | null = null) {
    const params = new URLSearchParams(window.location.search);
    params.set("kpi", "inspections");
    if (subset) params.set("subset", subset);
    else params.delete("subset");
    window.history.pushState(window.history.state, "", `${window.location.pathname}?${params.toString()}`);
    setKpiFocus({ subset });
    (document.querySelector(".admin-content") ?? window).scrollTo({ top: 0 });
  }

  function exitKpiFocus() {
    const params = new URLSearchParams(window.location.search);
    params.delete("kpi");
    params.delete("subset");
    const search = params.toString();
    window.history.pushState(window.history.state, "", `${window.location.pathname}${search ? `?${search}` : ""}`);
    setKpiFocus(null);
    (document.querySelector(".admin-content") ?? window).scrollTo({ top: 0 });
  }

  const { loading, error, reload } = useAdminResource(
    async () => {
      const [inspections, projectRows, templateRows, maintenanceRows] = await Promise.all([
        api.get<AmusementSafetyInspectionRow[]>("/api/v1/amusement/safety-inspections"),
        api.get<Array<{ id: string; projectName?: string }>>("/api/v1/amusement/projects").catch(() => []),
        api.get<Array<{ id: string; templateName?: string }>>("/api/v1/amusement/safety-templates").catch(() => []),
        api.get<Array<{ id: string; projectId?: string; deviceId?: string; result?: string; status?: string }>>("/api/v1/amusement/maintenance-records").catch(() => []),
      ]);
      setRows(inspections);
      setProjects(projectRows ?? []);
      setTemplates(templateRows ?? []);
      setMaintRows(maintenanceRows ?? []);
    },
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed, onStart: () => setGlobalError(null) },
  );

  const pendingRectification = rows.filter(isPendingRectification).length;
  const recheckPending = rows.filter(isRecheckPending).length;
  // KPI 改走统一明细端点（数字=明细合计同源）；失败/无权限回退本地列表计数并隐藏「完整明细」入口，体验不降级。
  const inspectionCountKpi = useMetricKpiValue(api, "amusement.inspection_count", {});
  const pendingRectKpi = useMetricKpiValue(api, "amusement.inspection_pending_rectification", {});
  const inspectionCountDisplay = inspectionCountKpi.status === "ready" && inspectionCountKpi.value !== null ? inspectionCountKpi.value : rows.length;
  const pendingRectDisplay = pendingRectKpi.status === "ready" && pendingRectKpi.value !== null ? pendingRectKpi.value : pendingRectification;

  const visibleRows = kpiFocus
    ? kpiFocus.subset === "pending_rectification"
      ? rows.filter(isPendingRectification)
      : kpiFocus.subset === "recheck_pending"
        ? rows.filter(isRecheckPending)
        : rows
    : rows;
  const pagedRows = usePagedRows(visibleRows, 10, `${kpiFocus?.subset ?? ""}`);

  const { busyAction, formError, setFormError, runAction } = useAdminAction({
    reload,
    setGlobalError,
    setActionResult,
    makeResult,
    fallbackMessage: TEXT.actionFailed,
  });

  /** 现场拍的照片、视频直接上传，取回真实附件编号；巡检尚未建立时不带业务编号。 */
  async function uploadEvidence(files: FileList | null, businessId: string | undefined, onUploaded: (rows: EvidenceFile[]) => void) {
    if (!files || files.length === 0) return;
    setUploading(true);
    setFormError("");
    try {
      const uploaded: EvidenceFile[] = [];
      for (const file of Array.from(files)) {
        const form = new FormData();
        form.append("file", file);
        form.append("business_type", "amusement_safety_inspection");
        form.append("attachment_role", file.type.startsWith("video") ? "video" : "photo");
        if (businessId) form.append("business_id", businessId);
        if (!api.postForm) throw new Error("当前客户端不支持文件上传。");
        const saved = await api.postForm<{ id: string; fileName?: string }>("/api/v1/evidence/attachments/upload", form);
        uploaded.push({ id: saved.id, fileName: saved.fileName ?? file.name });
      }
      onUploaded(uploaded);
    } catch (uploadError) {
      setFormError(uploadError instanceof Error ? uploadError.message : "证据上传失败。");
    } finally {
      setUploading(false);
    }
  }

  async function createInspection() {
    if (!createForm.projectId) {
      setFormError("请先选择巡检项目。");
      return;
    }
    // 373-R3：走点在工作手机上，提交前重读一次进度；配了点位的没走完不发请求，检查项由服务端取本轮走完的点位。
    const latest = walk ? (await readInspectionWalk(api, createForm.projectId)) ?? walk : null;
    if (latest) setWalk(latest);
    if (latest && !walkComplete(latest)) {
      setFormError(TEXT.walkIncomplete);
      return;
    }
    if (!latest && !createTitle.trim()) {
      setFormError(TEXT.createTitleRequired);
      return;
    }
    const pass = createForm.overallResult === "pass";
    // 合格必须带证据(后端 SAFETY_INSPECTION_EVIDENCE_REQUIRED);不合格/待整改可不带。
    if (pass && createEvidence.length === 0) {
      setFormError(TEXT.passEvidenceRequired);
      return;
    }
    // 229-R6（PGM:973「……状态流转不得只记状态不记时间……」）：巡检时间不再写死，由服务端取提交时刻。
    const request = {
      idempotencyKey: nextKey("amusement-safety-create"),
      operatorNote: "开放前安全巡检",
      evidenceAttachmentIds: evidenceIds(createEvidence),
      projectId: createForm.projectId,
      deviceId: createForm.deviceId.trim() || undefined,
      templateId: createForm.templateId || undefined,
      overallResult: createForm.overallResult,
      ...(latest ? {} : { items: [{ itemCode: "guardrail", itemName: createTitle, result: pass ? "pass" : "fail", severity: "high" }] }),
    };
    const ok = await runAction("amusement_safety_inspection_created", request, () => api.post("/api/v1/amusement/safety-inspections", request));
    if (ok) {
      setCreateOpen(false);
      setCreateEvidence([]);
    }
  }

  async function submitMaintenance() {
    if (!maintForm.projectId || !maintForm.vendorId.trim()) {
      setGlobalError("提交检修需选择项目并填写维保供应商编号。");
      return;
    }
    // 229-R1（BSM:1269「……记录检修单位、检修人员、结果和异常原因。」）：不合格须如实写异常说明，不再兜底。
    if (maintForm.result === "fail" && !maintForm.exceptionNote.trim()) {
      setGlobalError(TEXT.maintenanceExceptionRequired);
      return;
    }
    const request = {
      idempotencyKey: nextKey("amusement-maintenance"),
      projectId: maintForm.projectId,
      deviceId: maintForm.deviceId.trim() || undefined,
      maintenanceVendorId: maintForm.vendorId.trim(),
      engineerName: maintForm.engineerName.trim() || undefined,
      result: maintForm.result,
      exceptionNote: maintForm.result === "fail" ? maintForm.exceptionNote.trim() : undefined,
      // 229-R6：本页是后台网页，来源如实记 web。
      sourceTerminal: "web",
    };
    const ok = await runAction("amusement_maintenance_submitted", request, () => api.post("/api/v1/amusement/maintenance-records", request));
    if (ok) reload();
  }

  // 第十八批 N 段第 120 条 120-R6（BSM:993「检修完成后必须由主管确认，设施才能恢复营业。」）：确认人取当前登录主管，不再手填。
  async function confirmResume(id: string) {
    const request = { idempotencyKey: nextKey("amusement-maintenance-resume") };
    const ok = await runAction("amusement_maintenance_resumed", request, () => api.post(`/api/v1/amusement/maintenance-records/${id}/confirm-resume`, request));
    if (ok) reload();
  }

  async function submitInspection() {
    if (!selected) {
      setFormError(TEXT.noInspection);
      return;
    }
    const request = {
      idempotencyKey: nextKey("amusement-safety-submit"),
      attachmentIds: evidenceIds(actionEvidence),
      actionResult: "submitted",
      comment: "提交巡检",
    };
    if (await runAction("amusement_safety_inspection_submitted", request, () => api.post(`/api/v1/amusement/safety-inspections/${selected.id}/submit`, request))) setActionEvidence([]);
  }

  async function rectifyInspection() {
    if (!selected) {
      setFormError(TEXT.noInspection);
      return;
    }
    if (!rectifyNote.trim()) {
      setFormError(TEXT.rectifyNoteRequired);
      return;
    }
    const request = {
      idempotencyKey: nextKey("amusement-safety-rectify"),
      attachmentIds: evidenceIds(actionEvidence),
      actionResult: "rectified",
      comment: rectifyNote,
    };
    if (await runAction("amusement_safety_rectified", request, () => api.post(`/api/v1/amusement/safety-inspections/${selected.id}/rectify`, request))) setActionEvidence([]);
  }

  async function recheckInspection() {
    if (!selected) {
      setFormError(TEXT.noInspection);
      return;
    }
    if (!recheckResult) {
      setFormError(TEXT.recheckResultRequired);
      return;
    }
    const pass = recheckResult === "pass";
    if (pass && actionEvidence.length === 0) {
      setFormError(TEXT.recheckEvidenceRequired);
      return;
    }
    const request = {
      idempotencyKey: nextKey("amusement-safety-recheck"),
      attachmentIds: evidenceIds(actionEvidence),
      actionResult: recheckResult,
      // 不通过不发说明：服务端保留原巡检说明，动作记录结果为不通过。
      comment: pass ? "复检通过，提交重开审批" : undefined,
    };
    if (await runAction("amusement_safety_rechecked", request, () => api.post(`/api/v1/amusement/safety-inspections/${selected.id}/recheck`, request))) setActionEvidence([]);
  }

  async function approveReopen() {
    if (!selected) {
      setFormError(TEXT.noInspection);
      return;
    }
    const request = {
      idempotencyKey: nextKey("amusement-safety-approve-reopen"),
      action: "approve",
      reason: "整改复检通过，同意恢复开放",
      evidenceAttachmentIds: evidenceIds(actionEvidence),
    };
    if (await runAction("amusement_safety_reopen_approved", request, () => api.post(`/api/v1/amusement/safety-inspections/${selected.id}/approve-reopen`, request))) setActionEvidence([]);
  }

  function kpiFocusTitle(): string {
    if (kpiFocus?.subset === "pending_rectification") return TEXT.pendingRectification;
    if (kpiFocus?.subset === "recheck_pending") return TEXT.recheckPending;
    return TEXT.total;
  }

  function openInspection(id?: string) {
    const row = rows.find((item) => item.id === id);
    if (row) openInspectionDetail(row);
  }

  function openInspectionDetail(row: AmusementSafetyInspectionRow) {
    setDetail({
      title: `安全巡检明细 · ${displayNo(row)}`,
      fields: [
        { label: TEXT.inspectionNo, value: displayNo(row) },
        {
          label: TEXT.project,
          value: <TraceLink navigateTo={navigateTo} pageId="ADM-GOV-001" objectId={row.projectId}>{row.projectName ?? row.projectId ?? "-"}</TraceLink>,
        },
        { label: TEXT.overall, value: overallLabel(row) },
        { label: TEXT.inspectionStatus, value: formatBusinessStatus(row.inspectionStatus ?? row.status) },
        { label: TEXT.rectificationStatus, value: rectificationLabel(row.rectificationStatus) },
        { label: TEXT.reopenStatus, value: row.reopenStatus ? formatBusinessStatus(row.reopenStatus) : "-" },
        { label: TEXT.evidenceLabel, value: evidenceList(row) },
        ...(row.items?.some((item) => item.checkedAt) ? [{ label: "点位记录", value: pointRecords(row) }] : []),
        { label: TEXT.time, value: cnDate(row.inspectedAt ?? row.createdAt) },
      ],
    });
  }

  // 第十八批 BS 段收尾复核修正：「暂无数据」只占巡检表格区，一条巡检都没有时新建巡检等动作照样显示。
  const inspectionsTable = (
    <AdminDataState loading={false} error={null} empty={rows.length === 0}><div className="admin-table-scroll">
      <table className="admin-table" data-testid="amusement-safety-table">
        <thead><tr><th>{TEXT.select}</th><th>{TEXT.inspectionNo}</th><th>{TEXT.project}</th><th>{TEXT.overall}</th><th>{TEXT.inspectionStatus}</th><th>{TEXT.rectificationStatus}</th><th>{TEXT.reopenStatus}</th><th>{TEXT.evidenceLabel}</th><th>{TEXT.time}</th><th>详情</th></tr></thead>
        <tbody>
          {pagedRows.pageRows.map((row) => (
            <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`amusement-safety-row-${row.id}`}
              onClick={() => openInspectionDetail(row)}
              onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openInspectionDetail(row); } }}>
              <td onClick={(event) => event.stopPropagation()}><input type="radio" aria-label={`选择此安全巡检 ${row.id}`} data-testid={`amusement-safety-select-${row.id}`} checked={(selected?.id ?? "") === row.id} onChange={() => setSelectedId(row.id)} /></td>
              <td>{displayNo(row)}</td>
              <td onClick={(event) => event.stopPropagation()}><TraceLink navigateTo={navigateTo} pageId="ADM-GOV-001" objectId={row.projectId}>{row.projectName ?? row.projectId ?? "-"}</TraceLink></td>
              <td>{overallLabel(row)}</td>
              <td>{formatBusinessStatus(row.inspectionStatus ?? row.status)}</td>
              <td>{rectificationLabel(row.rectificationStatus)}</td>
              <td>{row.reopenStatus ? formatBusinessStatus(row.reopenStatus) : "-"}</td>
              <td>{evidenceList(row)}</td>
              <td>{cnDate(row.inspectedAt ?? row.createdAt)}</td>
            <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看安全巡检详情" onClick={(event) => { event.stopPropagation(); openInspectionDetail(row); }}>查看详情</button></td></tr>
          ))}
        </tbody>
      </table>
      <TablePager testid="amusement-safety-pager" page={pagedRows.page} pageCount={pagedRows.pageCount} total={pagedRows.total} onPrev={pagedRows.prev} onNext={pagedRows.next} />
    </div></AdminDataState>
  );

  return (
    <section data-testid="amusement-safety-page">
      <AdminPageHeader title={TEXT.title} description={TEXT.description} />
      <AdminDataState loading={loading} error={error} onRetry={reload}>
        {kpiFocus ? (
          <>
            <div className="admin-state" data-testid="amusement-safety-kpi-focus-banner">
              正在查看：{kpiFocusTitle()}（{visibleRows.length}）
              <button type="button" data-testid="amusement-safety-kpi-focus-clear" onClick={exitKpiFocus}>{TEXT.focusClear}</button>
            </div>
            {inspectionsTable}
          </>
        ) : (
          <>
            <div className="admin-kpi-grid" data-testid="amusement-safety-summary">
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>{TEXT.total}</span><button type="button" className="admin-kpi-value" data-testid="amusement-safety-kpi-total" onClick={() => enterKpiFocus()}>{inspectionCountDisplay}</button><small>巡检数{inspectionCountKpi.status === "ready" ? <> · <MetricDetailLink navigateTo={navigateTo} metric="amusement.inspection_count" testid="amusement-safety-metric-detail-total" /></> : null}</small></div>
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>{TEXT.pendingRectification}</span><button type="button" className="admin-kpi-value" data-testid="amusement-safety-kpi-pending-rectification" onClick={() => enterKpiFocus("pending_rectification")}>{pendingRectDisplay}</button><small>待整改数{pendingRectKpi.status === "ready" ? <> · <MetricDetailLink navigateTo={navigateTo} metric="amusement.inspection_pending_rectification" testid="amusement-safety-metric-detail-pending-rectification" /></> : null}</small></div>
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>{TEXT.recheckPending}</span><button type="button" className="admin-kpi-value" data-testid="amusement-safety-kpi-recheck-pending" onClick={() => enterKpiFocus("recheck_pending")}>{recheckPending}</button><small>待复检审批数</small></div>
              <div className="admin-kpi-card"><span>{TEXT.selected}</span><strong className="admin-kpi-value--text" title={selected ? displayNo(selected) : "-"}>{selected ? displayNo(selected) : "-"}</strong><small>{selected?.rectificationStatus ? rectificationLabel(selected.rectificationStatus) : formatBusinessStatus(selected?.status)}</small></div>
            </div>

            <div className="admin-form-row" data-testid="amusement-safety-create-form">
              <PermissionButton permissionsState={effectivePermissions} permissions={["amusement.safety_inspection.create"]} data-testid="amusement-safety-create-open" onClick={() => { setFormError(""); setCreateOpen(true); }}>＋ {TEXT.create}</PermissionButton>
            </div>
            <GuidedFlowModal
              open={createOpen}
              title={TEXT.create}
              testId="amusement-safety-guided"
              submitTestId="amusement-safety-create"
              submitLabel={TEXT.create}
              submitting={busyAction !== ""}
              error={formError || undefined}
              onClose={() => { setCreateOpen(false); setCreateEvidence([]); }}
              onSubmit={() => void createInspection()}
              steps={[
                {
                  title: "巡检项",
                  description: "填写开放前安全巡检的检查项说明。",
                  validate: () => (!createForm.projectId ? "请先选择巡检项目。" : !walk && !createTitle.trim() ? TEXT.createTitleRequired
                    : createForm.overallResult === "pass" && createEvidence.length === 0 ? TEXT.passEvidenceRequired : null),
                  content: (
                    <>
                      <label>巡检项目<select data-testid="amusement-safety-create-project" value={createForm.projectId} onChange={(e) => setCreateForm({ ...createForm, projectId: e.target.value })}>
                        <option value="">选择项目</option>
                        {projects.map((p) => (<option key={p.id} value={p.id}>{p.projectName ?? p.id}</option>))}
                      </select></label>
                      <label>巡检模板<select data-testid="amusement-safety-create-template" value={createForm.templateId} onChange={(e) => setCreateForm({ ...createForm, templateId: e.target.value })}>
                        <option value="">选择模板（可空）</option>
                        {templates.map((t) => (<option key={t.id} value={t.id}>{t.templateName ?? t.id}</option>))}
                      </select></label>
                      <label>设备码<input data-testid="amusement-safety-create-device" placeholder="设备码（可空=项目级巡检）" value={createForm.deviceId} onChange={(e) => setCreateForm({ ...createForm, deviceId: e.target.value })} /></label>
                      <label>巡检结果<select data-testid="amusement-safety-create-result" value={createForm.overallResult} onChange={(e) => setCreateForm({ ...createForm, overallResult: e.target.value })}>
                        <option value="pass">合格</option>
                        <option value="fail">不合格</option>
                        <option value="pending_rectification">待整改</option>
                      </select></label>
                      {walk ? <AmusementInspectionWalkPanel view={walk} /> : (
                        <label>{TEXT.createTitle}<input data-testid="amusement-safety-create-title" value={createTitle} onChange={(event) => setCreateTitle(event.target.value)} /></label>
                      )}
                      <label>{TEXT.evidenceUpload}<input type="file" multiple accept="image/*,video/*" data-testid="amusement-safety-create-evidence-upload" disabled={uploading} onChange={(e) => void uploadEvidence(e.target.files, undefined, (rows) => setCreateEvidence((prev) => [...prev, ...rows]))} /></label>
                      {createEvidence.length > 0 ? <span data-testid="amusement-safety-create-evidence-files">{createEvidence.map((file) => file.fileName).join("、")}</span> : null}
                    </>
                  ),
                },
              ]}
              summary={[walk ? { label: "巡检点位", value: `已记录 ${walk.walk.length}/${walk.points.length}` }
                : { label: TEXT.createTitle, value: createTitle.trim() || "未填写" }]}
            />
            <div className="admin-form-grid" data-testid="amusement-safety-action-form">
              <label>{TEXT.rectifyNote}<input data-testid="amusement-safety-rectify-note" value={rectifyNote} onChange={(event) => setRectifyNote(event.target.value)} /></label>
              <label>{TEXT.evidenceUpload}<input type="file" multiple accept="image/*,video/*" data-testid="amusement-safety-action-evidence-upload" disabled={uploading} onChange={(e) => void uploadEvidence(e.target.files, selected?.id, (rows) => setActionEvidence((prev) => [...prev, ...rows]))} /></label>
              {actionEvidence.length > 0 ? <span data-testid="amusement-safety-action-evidence-files">{actionEvidence.map((file) => file.fileName).join("、")}</span> : null}
              <label>{TEXT.recheckResult}<select data-testid="amusement-safety-recheck-result" value={recheckResult} onChange={(event) => setRecheckResult(event.target.value)}>
                <option value="">请选择</option>
                <option value="pass">通过</option>
                <option value="fail">不通过</option>
              </select></label>
            </div>
            <div className="admin-form-row" data-testid="amusement-safety-actions">
              <PermissionButton permissionsState={effectivePermissions} permissions={["amusement.safety_inspection.submit"]} data-testid="amusement-safety-submit" disabled={busyAction !== ""} onClick={() => void submitInspection()}>{TEXT.submit}</PermissionButton>
              <PermissionButton permissionsState={effectivePermissions} permissions={["amusement.safety_inspection.rectify"]} data-testid="amusement-safety-rectify" disabled={busyAction !== ""} onClick={() => void rectifyInspection()}>{TEXT.rectify}</PermissionButton>
              <PermissionButton permissionsState={effectivePermissions} permissions={["amusement.safety_inspection.recheck"]} data-testid="amusement-safety-recheck" disabled={busyAction !== ""} onClick={() => void recheckInspection()}>{TEXT.recheck}</PermissionButton>
              <PermissionButton permissionsState={effectivePermissions} permissions={["amusement.safety_inspection.approve_reopen"]} data-testid="amusement-safety-approve-reopen" disabled={busyAction !== ""} onClick={() => void approveReopen()}>{TEXT.approveReopen}</PermissionButton>
            </div>
            <div className="admin-muted-action" data-testid="amusement-safety-boundary">{TEXT.boundary}</div>
            <h3>定期检修 / 主管恢复营业</h3>
            <div className="admin-table-scroll">
              <table className="admin-table" data-testid="amusement-maintenance-table">
                <thead><tr><th>项目</th><th>设备</th><th>检修结果</th><th>状态</th><th>操作</th></tr></thead>
                <tbody>
                  {maintRows.map((r) => (
                    <tr key={r.id} data-testid={`amusement-maintenance-${r.id}`}>
                      <td>{r.projectId ?? "-"}</td>
                      <td>{r.deviceId ?? "-"}</td>
                      <td>{formatBusinessStatus(r.result)}</td>
                      <td>{formatBusinessStatus(r.status)}</td>
                      <td>{r.result === "pass" && r.status !== "confirmed" ? (
                        <PermissionButton permissionsState={effectivePermissions} permissions={["amusement.maintenance.confirm"]} data-testid={`amusement-maintenance-resume-${r.id}`} onClick={() => void confirmResume(r.id)}>确认复工</PermissionButton>
                      ) : "—"}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="admin-inline-form" data-testid="amusement-maintenance-form">
              <select aria-label="检修项目" value={maintForm.projectId} onChange={(e) => setMaintForm({ ...maintForm, projectId: e.target.value })}>
                <option value="">选择项目</option>
                {projects.map((p) => (<option key={p.id} value={p.id}>{p.projectName ?? p.id}</option>))}
              </select>
              <input aria-label="检修设备码" placeholder="设备码（可空）" value={maintForm.deviceId} onChange={(e) => setMaintForm({ ...maintForm, deviceId: e.target.value })} />
              <input aria-label="维保供应商编号" placeholder="维保供应商编号" value={maintForm.vendorId} onChange={(e) => setMaintForm({ ...maintForm, vendorId: e.target.value })} />
              <input aria-label="工程师" placeholder="工程师（可空）" value={maintForm.engineerName} onChange={(e) => setMaintForm({ ...maintForm, engineerName: e.target.value })} />
              <select aria-label="检修结果" value={maintForm.result} onChange={(e) => setMaintForm({ ...maintForm, result: e.target.value })}>
                <option value="pass">合格（可复工）</option>
                <option value="fail">不合格</option>
              </select>
              {maintForm.result === "fail" ? (<input aria-label="异常说明" placeholder="异常说明" value={maintForm.exceptionNote} onChange={(e) => setMaintForm({ ...maintForm, exceptionNote: e.target.value })} />) : null}
              <PermissionButton permissionsState={effectivePermissions} permissions={["amusement.maintenance.submit"]} data-testid="amusement-maintenance-submit" onClick={() => void submitMaintenance()}>提交检修</PermissionButton>
            </div>
            {formError ? <div data-testid="amusement-safety-error" className="admin-inline-error">{formError}</div> : null}

            {inspectionsTable}
          </>
        )}
      </AdminDataState>
      {/* 第十八批 BS 段收尾复核修正（BSM:1300 抽检频次「由后台配置」；第十八批裁决 76「每个点位生成一张码贴在现场」）：点位清单与抽检间隔
          在第一次巡检之前就要配，规则块不受巡检列表的读取与空态闸（KPI 聚焦时不显示），块内读取失败照旧提示。 */}
      {kpiFocus ? null : (
        <AmusementInspectionRulesSection api={api} setActionResult={setActionResult} setGlobalError={setGlobalError}
          effectivePermissions={effectivePermissions} projects={projects} />
      )}
      {kpiFocus ? null : <AmusementDeviceLedgerSection api={api} setActionResult={setActionResult} setGlobalError={setGlobalError} effectivePermissions={effectivePermissions}
        navigateTo={navigateTo} openInspection={openInspection} projects={projects} />}
      {kpiFocus ? null : <AmusementIncidentSection api={api} setActionResult={setActionResult} setGlobalError={setGlobalError} effectivePermissions={effectivePermissions} />}
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </section>
  );
}
