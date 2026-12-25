// 文件版本：V0.27
import React from "react";
import { QRCodeSVG } from "qrcode.react";
import { buildCustomerLink } from "@complex/customer-core/links";
import { customerLinkHost } from "../client/adminClient";
import { BarServiceResponsibilityPanel } from "./BarServiceResponsibilityPanel";
import { BarSalesBackfillPanel, guestSourceLabel } from "./BarSessionBackfill";
import { BarReservationLifecycleActions, holdReleaseReasonLabel, reservationArchiveLabel } from "./BarReservationLifecycleActions";
import { BarDepositRulesSection } from "./BarDepositRulesSection";
import { BarOpenFirstOrder, type FirstOrder } from "./BarOpenFirstOrder";
import { BarInvitationEntryReviewPanel } from "./BarInvitationEntryReviewPanel";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { usePagedRows, TablePager } from "../components/TablePager";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { loadSecondary, loadSecondaryIfPermitted, useAdminResource } from "../hooks/useAdminResource";
import { hasPermissions } from "../security/PermissionGate";
import { BarVenueSelect } from "../components/BarVenueSelect";
import { TraceLink } from "../components/TraceLink";
import { useSelectedRow } from "../hooks/useSelectedRow";
import { Can, PermissionButton } from "../security/Can";
import { RowDetailDrawer, cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { firstSubmitTime, forgetSubmitTime } from "../../shared/operationKey";
import type { AdminPageProps, BarReservationRow, BarStaffBookingSuspensionRow, BarTableRow, BarTableSessionRow } from "../types";

const BAR_CHECKIN_PERMISSION = "bar.table.guest_checkin";
const BAR_TRANSFER_PERMISSION = "bar.table_session.transfer";
const BAR_MERGE_PERMISSION = "bar.table_session.merge";
// 第十批 TK-27-R3（BSM L1079「拆台：由授权岗位操作」）。
const BAR_SPLIT_PERMISSION = "bar.table_session.split";
// 第十八批 AB 段第 190 条 190-R3：transfer_undo＝撤销最近一次转台（接口路径 transfer-undo）。
type SessionActionKind = "transfer" | "merge" | "split" | "transfer_undo";

/** 拆台人工归属文本：每行「ID=会话ID」，空行忽略（订单、邀请、成员三框共用）。 */
function parseIdAssignments(text: string): { id: string; sessionId: string }[] {
  return text.split(/\r?\n/).map((line) => line.trim()).filter(Boolean).map((line) => {
    const [id = "", sessionId = ""] = line.split("=").map((part) => part.trim());
    return { id, sessionId };
  });
}
const BAR_INVITATION_PERMISSION = "bar.reservation.invitation.manage";
const BAR_TABLE_MANAGE_PERMISSION = "bar.table.manage";
const BAR_RESERVATION_CREATE_PERMISSION = "bar.reservation.create";
const BAR_SESSION_CREATE_PERMISSION = "bar.table_session.create";
// 第十八批 EI 段 739-R1：带首单开台另须有下单权限（后端同判）。
const BAR_ORDER_CREATE_PERMISSION = "bar.order.create";
// 第十批 TK-27-R2（BSM L1058）：清台登记恢复空闲与开台同权限码。
const BAR_TABLE_OPEN_CLOSE_PERMISSION = "bar.table.open_close";
// 第十八批 C 段第 15 条（BSM L1468「……自动停用其代订权限，由店长复核后恢复」）。
const BAR_STAFF_BOOKING_RESTORE_PERMISSION = "bar.staff_booking.restore";
// 第十八批 AA 段第 206 条 206-R2（ENUM:100「台位停用与恢复由店长及以上操作，填原因留痕」）。
const BAR_TABLE_DISABLE_PERMISSION = "bar.table.disable";
// 同上（ENUM:100「桌台/卡座/吧台位状态｜空闲、已预留、已开台、待清台、停用、异常」，PGM:287 状态全中文）：台位状态按 ENUM 名称显示。
// 第十八批 AK 段第 226 条 226-R2：加「异常」（ENUM:100「异常由系统告警或人工登记进入，处置完成后由当班主管确认恢复，全程留痕。」）。
const TABLE_STATUS_LABELS: Record<string, string> = { active: "空闲", opened: "已开台", pending_clear: "待清台", disabled: "停用", abnormal: "异常" };
// 第十八批 AK 段第 230 条 230-R2（BSM:1058「店长及以上可人工取消预留，必须填原因并留痕。」）。
const BAR_RESERVATION_CANCEL_PERMISSION = "bar.reservation.cancel";
function tableStatusLabel(row: BarTableRow) {
  if (row.heldReservationId) return "已预留";
  return (row.status ? TABLE_STATUS_LABELS[row.status] : undefined) ?? formatBusinessStatus(row.status);
}

/** 本地日期时间（datetime-local）→ UTC 时刻串；同一输入总得同一串，重复提交时请求内容逐字不变。 */
function localDateTimeToUtc(value: string) {
  const at = new Date(value);
  const two = (n: number) => String(n).padStart(2, "0");
  return `${at.getUTCFullYear()}-${two(at.getUTCMonth() + 1)}-${two(at.getUTCDate())}T${two(at.getUTCHours())}:${two(at.getUTCMinutes())}:00Z`;
}

/** 裁决第十三批第 7 条员工代订核对受限：员工录入的客人手机号去掉空格与横线（与后端同口径）。 */
function normalizedPhone(value: string) {
  return value.replace(/[\s-]/g, "");
}

export function BarTableSessionsPage({ api, user, setActionResult, setGlobalError, effectivePermissions, focusObjectId, navigateTo, reportViewedObjects }: AdminPageProps) {
  const [tables, setTables] = React.useState<BarTableRow[]>([]);
  const [reservations, setReservations] = React.useState<BarReservationRow[]>([]);
  const [reservationNotice, setReservationNotice] = React.useState<string | null>(null);
  // 第十八批 AU 段第 265 条 265-R2（BSM:569「想恢复点「取消存档」即可」）：默认不列已存档订台，勾选后带 include_archived=true 重新拉取（同员工档案页）。
  const [includeArchivedReservations, setIncludeArchivedReservations] = React.useState(false);
  const includeArchivedReservationsRef = React.useRef(false);
  const [sessions, setSessions] = React.useState<BarTableSessionRow[]>([]);
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => reportViewedObjects?.("bar_reservation", reservations), [reservations, reportViewedObjects]);
  React.useEffect(() => reportViewedObjects?.("bar_table_session", sessions), [sessions, reportViewedObjects]);
  const [suspensions, setSuspensions] = React.useState<BarStaffBookingSuspensionRow[]>([]);
  const canRestoreStaffBooking = hasPermissions(effectivePermissions, [BAR_STAFF_BOOKING_RESTORE_PERMISSION]);
  const { setSelectedId, selected: selectedReservation } = useSelectedRow(reservations);
  const [selectedSessionId, setSelectedSessionId] = React.useState("");
  // dev 假值预填已去掉：目标卡座/目标会话必须由操作人显式填写，防误转误合。
  const [targetTableId, setTargetTableId] = React.useState("");
  const [targetServiceStaffId, setTargetServiceStaffId] = React.useState("");
  const [mergedSessionId, setMergedSessionId] = React.useState("");
  // 拆台（BSM L1079）：拆台方式 / 单独拆出的原台会话 / 并台期间无法自动确认归属的订单的人工归属。
  const [splitMode, setSplitMode] = React.useState<"last_merge" | "single" | "all">("last_merge");
  const [splitSessionId, setSplitSessionId] = React.useState("");
  const [splitAssignments, setSplitAssignments] = React.useState("");
  // 第十八批 T 段第 167 条 167-R3b（BSM:1079）：并台期间新发出的邀请及其已接受、已入场成员首次拆台前的原台分配。
  const [splitInvitationAssignments, setSplitInvitationAssignments] = React.useState("");
  const [splitMemberAssignments, setSplitMemberAssignments] = React.useState("");
  // 第十八批 AB 段第 190 条（控制席并入；BSM:1079「记录内容包括操作类型、原因、操作人、时间……」）：转/合/拆原因不预填，由操作人如实填写。
  const [actionReason, setActionReason] = React.useState("");
  const [invitationMemberId, setInvitationMemberId] = React.useState("");
  // 第十八批 AK 段第 230 条 230-R2：人工取消订台的原因（必填，不预填）。
  const [cancelReason, setCancelReason] = React.useState("");
  const [invitationCopyNotice, setInvitationCopyNotice] = React.useState<{ link: string; text: string } | null>(null);
  const [barError, setBarError] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  // 引导式流程 phase-5：新建卡座收起为主按钮 + 分步引导弹窗（订台/开台/转合拆等操作流不动）。
  const [tableCreateOpen, setTableCreateOpen] = React.useState(false);
  const [tableCreateError, setTableCreateError] = React.useState("");
  // 从零起单三表单：新建卡座 / 新建订台（代客）/ 开台。全站零英文，受权限按钮约束。
  const [newTable, setNewTable] = React.useState({ barId: "", tableName: "", tableType: "card_seat", capacity: "4", minimumSpendYuan: "0", spaceId: "" });
  // 第十八批 BL 段第 380 条 380-R2（BSM:717「酒吧要知道桌台、卡座、吧台属于哪个空间和商户。」）：新建卡座的所属空间——弹窗打开且已选所属酒吧时，
  // 取该酒吧名下启用中的空间；换酒吧时清空已选空间并重取。
  const [tableSpaceOptions, setTableSpaceOptions] = React.useState<Array<{ id: string; spaceName?: string }>>([]);
  React.useEffect(() => {
    if (!tableCreateOpen || !newTable.barId) {
      setTableSpaceOptions((prev) => (prev.length ? [] : prev));
      return undefined;
    }
    let cancelled = false;
    api.get<Array<{ id: string; spaceName?: string }>>("/api/v1/bar/tables/space-options?bar_id=" + encodeURIComponent(newTable.barId)).then(
      (rows) => { if (!cancelled) setTableSpaceOptions(Array.isArray(rows) ? rows : []); },
      (actionError) => {
        if (cancelled) return;
        setTableSpaceOptions([]);
        setGlobalError(actionError instanceof Error ? actionError.message : "可选空间读取失败");
      });
    return () => { cancelled = true; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [api, tableCreateOpen, newTable.barId]);
  const [newReservation, setNewReservation] = React.useState({ barId: "", tableId: "", guestCount: "2", salespersonUserId: "", customerPhone: "", latestArrivalAt: "" });
  const [qrTableId, setQrTableId] = React.useState("");
  const [newSession, setNewSession] = React.useState({ barId: "", tableId: "", reservationId: "", guestCount: "2", customerPhone: "", salesStaffId: "", serviceStaffId: "" });
  // 第十八批 EI 段 739-R4（BSM:1065 有最低消费的台位选够首单才能开台并提交首单）：选定台位的首单；换台位清空重选。
  const [firstOrder, setFirstOrder] = React.useState<FirstOrder>({ items: [], amountCent: 0 });
  const [firstOrderId, setFirstOrderId] = React.useState("");
  const openTable = tables.find((row) => row.id === newSession.tableId.trim());
  const belowMinimum = Boolean(openTable) && firstOrder.amountCent < (openTable?.minConsumptionCent ?? 0);
  function pickSessionTable(tableId: string) {
    setNewSession((p) => ({ ...p, tableId }));
    setFirstOrder({ items: [], amountCent: 0 });
  }
  // 行明细抽屉：三张业务表整行可点 → 完整字段（状态中文·开台/关台/预定时间中文）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);

  function openSessionDetail(row: BarTableSessionRow) {
    setDetail({
      title: `开台会话明细 · ${row.id}`,
      fields: [
        { label: "会话", value: row.id },
        { label: "卡座", value: row.tableId ?? "—" },
        { label: "所属酒吧", value: row.barId ?? "—" },
        { label: "营业日", value: cnDate(row.businessDate) },
        { label: "人数", value: row.guestCount ?? "—" },
        // 第十八批 K 段 95-R1（BSM:1021「自来客由该来源记录定义」）：来源与销售分列，销售为空不再一律显示成自来客。
        { label: "客人来源", value: guestSourceLabel(row.guestSource) },
        { label: "销售", value: row.salesStaffId ?? "无" },
        { label: "服务员", value: row.serviceStaffId ?? "—" },
        { label: "状态", value: formatBusinessStatus(row.status) },
        { label: "版本", value: row.sessionVersion ?? "—" },
        { label: "开台时间", value: cnDate(row.openedAt) },
        { label: "关台时间", value: cnDate(row.closedAt) },
      ],
    });
  }

  function openReservationDetail(row: BarReservationRow) {
    setDetail({
      title: `订台预定明细 · ${row.id}`,
      fields: [
        { label: "预定号", value: row.id },
        { label: "卡座", value: row.tableId ?? "—" },
        { label: "所属酒吧", value: row.barId ?? "—" },
        { label: "客户", value: row.customerId ?? "—" },
        { label: "人数", value: row.guestCount ?? "—" },
        { label: "定金状态", value: formatBusinessStatus(row.depositStatus) },
        { label: "状态", value: formatBusinessStatus(row.status) },
        { label: "预定时间", value: cnDate(row.reservedAt) },
        { label: "到店时间", value: cnDate(row.arrivedAt) },
        { label: "释放原因", value: holdReleaseReasonLabel(row) },
        { label: "创建时间", value: cnDate(row.createdAt) },
      ],
    });
  }

  function openTableDetail(row: BarTableRow) {
    setDetail({
      title: `卡座明细 · ${row.tableCode ?? row.tableName ?? row.id}`,
      fields: [
        { label: "卡座编号", value: row.id },
        { label: "卡座", value: row.tableCode ?? row.tableName ?? "—" },
        { label: "所属酒吧", value: row.barId ?? "—" },
        { label: "容量", value: row.capacity ?? row.guestLimit ? `${row.capacity ?? row.guestLimit} 人` : "—" },
        { label: "状态", value: tableStatusLabel(row) },
      ],
    });
  }

  const { loading, error, reload } = useAdminResource(
    async () => {
      // 副资源容错（外包页范式）：订台预定是卡座/开台会话之外的独立面板，可能因权限/500 单独失败——
      // 降级为区块提示，不拖垮卡座与开台会话主内容。
      // 原第四个 /bar/orders 拉取结果从未被使用却会拖垮整页（一失败即整页白屏），已删除。
      const [tableRows, reservationRes, sessionRows, suspensionRes] = await Promise.all([
        api.get<BarTableRow[]>("/api/v1/bar/tables"),
        loadSecondary(() => api.get<BarReservationRow[]>(includeArchivedReservationsRef.current
          ? "/api/v1/bar/reservations?include_archived=true" : "/api/v1/bar/reservations"), [] as BarReservationRow[]),
        api.get<BarTableSessionRow[]>("/api/v1/bar/table-sessions"),
        loadSecondaryIfPermitted(canRestoreStaffBooking,
          () => api.get<BarStaffBookingSuspensionRow[]>("/api/v1/bar/staff-booking-suspensions"), [] as BarStaffBookingSuspensionRow[]),
      ]);
      setSuspensions(suspensionRes.data);
      setTables(tableRows);
      setReservations(reservationRes.data);
      setReservationNotice(reservationRes.notice);
      setSessions(sessionRows);
      setSelectedSessionId((current) => current || sessionRows[0]?.id || "");
    },
    { onError: setGlobalError, fallbackMessage: "卡座数据读取失败" },
  );

  const selectedTable = (selectedReservation
    ? tables.find((table) => table.id === selectedReservation.tableId)
    : undefined) ?? tables[0];
  const selectedSession = sessions.find((session) => session.id === selectedSessionId) ?? sessions[0];

  function fail(message: string) {
    setBarError(message);
    return false;
  }

  function validateSessionAction(kind: SessionActionKind) {
    if (!selectedSession?.id) return fail("请先选择要操作的开台会话。");
    if (!actionReason.trim()) return fail("转卡、合并、拆台必须填写原因。");
    if (kind === "transfer") {
      if (!targetTableId.trim()) return fail("请输入目标卡座编号。");
      if (!targetServiceStaffId.trim()) return fail("请明确目标卡座的实际当班接手人，不能默认原人跟随客人。");
      if (targetTableId.trim() === selectedSession.tableId) return fail("目标卡座不能与当前卡座相同。");
    }
    if (kind === "merge") {
      if (!mergedSessionId.trim()) return fail("请输入要合并的目标会话编号。");
      if (mergedSessionId.trim() === selectedSession.id) return fail("不能把会话合并到自身。");
    }
    if (kind === "split") {
      if (splitMode === "single" && !splitSessionId.trim()) return fail("任选一台拆出时请填写要拆出的原台会话编号。");
      if (parseIdAssignments(splitAssignments).some((row) => !row.id || !row.sessionId)) return fail("订单归属每行须为「订单编号=会话编号」。");
      if (parseIdAssignments(splitInvitationAssignments).some((row) => !row.id || !row.sessionId)) return fail("邀请归属每行须为「订台编号=会话编号」。");
      if (parseIdAssignments(splitMemberAssignments).some((row) => !row.id || !row.sessionId)) return fail("成员归属每行须为「成员编号=会话编号」。");
    }
    setBarError("");
    return true;
  }

  async function runSessionAction(kind: SessionActionKind) {
    if (!validateSessionAction(kind) || !selectedSession?.id) return;
    setSubmitting(true);
    setGlobalError(null);
    try {
      const body = kind === "transfer_undo"
        ? { reason: actionReason.trim(), sessionVersion: selectedSession.sessionVersion ?? 1 }
        : kind === "transfer"
        ? { targetTableId: targetTableId.trim(), targetServiceStaffId: targetServiceStaffId.trim(), reason: actionReason.trim(), sessionVersion: selectedSession.sessionVersion ?? 1 }
        : kind === "merge"
          ? { mergedSessionId: mergedSessionId.trim(), reason: actionReason.trim(), primarySessionVersion: selectedSession.sessionVersion ?? 1, mergedSessionVersion: 1 }
          : {
              mode: splitMode, splitSessionId: splitMode === "single" ? splitSessionId.trim() : undefined,
              orderAssignments: parseIdAssignments(splitAssignments).map(({ id, sessionId }) => ({ orderId: id, sessionId })),
              invitationAssignments: parseIdAssignments(splitInvitationAssignments).map(({ id, sessionId }) => ({ reservationId: id, sessionId })),
              memberAssignments: parseIdAssignments(splitMemberAssignments).map(({ id, sessionId }) => ({ memberId: id, sessionId })),
              reason: actionReason.trim(), primarySessionVersion: selectedSession.sessionVersion ?? 1,
            };
      const result = await api.post(`/api/v1/bar/table-sessions/${encodeURIComponent(selectedSession.id)}/${kind === "transfer_undo" ? "transfer-undo" : kind}`, body);
      setActionResult({ action: `bar_table_session_${kind}`, status: kind === "transfer_undo" ? "transfer_undone" : kind === "transfer" ? "transferred" : kind === "merge" ? "merged" : "split", sessionId: selectedSession.id, result });
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "卡座会话操作失败";
      setBarError(message);
      setGlobalError(message);
      setActionResult({ action: `bar_table_session_${kind}`, status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 第十批 TK-27-R2（BSM L1058「由负责该台位的服务员完成清理后在系统登记恢复空闲，散台与卡座同一动作」）。
  async function clearTable(table: BarTableRow) {
    setSubmitting(true);
    setGlobalError(null);
    try {
      const result = await api.post(`/api/v1/bar/tables/${encodeURIComponent(table.id)}/clear`, {});
      setActionResult({ action: "bar_table_clear", status: "cleared", tableId: table.id, result });
      setBarError("");
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "清台登记失败";
      setBarError(message);
      setGlobalError(message);
      setActionResult({ action: "bar_table_clear", status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 第十八批 AA 段第 206 条 206-R2：空闲台位停用、停用台位恢复，原因必填（空则不发）；能否停用由服务端按台位当前状态判。
  async function changeTableStatus(table: BarTableRow, disable: boolean) {
    const label = disable ? "停用" : "恢复";
    const reason = window.prompt(`${label}原因（必填）：`)?.trim();
    if (!reason) {
      setBarError(`${label}台位须填写原因。`);
      return;
    }
    const action = disable ? "bar_table_disabled" : "bar_table_enabled";
    setSubmitting(true);
    setGlobalError(null);
    try {
      const result = await api.post(`/api/v1/bar/tables/${encodeURIComponent(table.id)}/${disable ? "disable" : "enable"}`, { reason });
      setActionResult({ action, status: disable ? "disabled" : "enabled", tableId: table.id, result });
      setBarError("");
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : `${label}台位失败`;
      setBarError(message);
      setGlobalError(message);
      setActionResult({ action, status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 第十八批 AK 段第 226 条 226-R2（ENUM:100、BSM:1058；第十八批裁决 53）：空闲或待清台的台位登记异常、异常台位由当班主管确认恢复，
  // 原因必填（空则不发）；能否登记、谁能确认由服务端判。
  async function changeTableAbnormal(table: BarTableRow, mark: boolean) {
    const label = mark ? "登记异常" : "确认恢复";
    const reason = window.prompt(`${label}原因（必填）：`)?.trim();
    if (!reason) {
      setBarError(`${label}须填写原因。`);
      return;
    }
    const action = mark ? "bar_table_abnormal_marked" : "bar_table_abnormal_resolved";
    setSubmitting(true);
    setGlobalError(null);
    try {
      const tableId = encodeURIComponent(table.id);
      const result = await api.post(mark ? `/api/v1/bar/tables/${tableId}/abnormal` : `/api/v1/bar/tables/${tableId}/abnormal/resolve`, { reason });
      setActionResult({ action, status: mark ? "abnormal" : "restored", tableId: table.id, result });
      setBarError("");
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : `${label}失败`;
      setBarError(message);
      setGlobalError(message);
      setActionResult({ action, status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 新建卡座：只录可进人数一个数，即邀请函名额（第十八批 Q 段 151-R2，BSM:1036、ENUM:105）；低消按元填、后端按分存。
  // 返回中文错误文案则校验不过，null=放行（供弹窗步内校验 + 提交双保险共用）。
  function newTableValidationMessage(): string | null {
    if (!newTable.barId.trim()) return "新建卡座请填写所属酒吧。";
    if (!newTable.tableName.trim()) return "新建卡座请填写卡座名称。";
    if (!newTable.spaceId) return "新建卡座请选择所属空间。";
    const cap = Number(newTable.capacity);
    if (!Number.isFinite(cap) || cap <= 0) return "可进人数必须大于 0。";
    const spend = Number(newTable.minimumSpendYuan);
    if (!Number.isFinite(spend) || spend < 0) return "低消金额不能为负。";
    return null;
  }

  async function createTable() {
    const message = newTableValidationMessage();
    if (message) {
      setTableCreateError(message);
      return;
    }
    setSubmitting(true);
    setGlobalError(null);
    try {
      const result = await api.post("/api/v1/bar/tables", {
        barId: newTable.barId.trim(),
        tableName: newTable.tableName.trim(),
        tableType: newTable.tableType,
        capacity: Number(newTable.capacity),
        minimumSpendCent: Math.round(Number(newTable.minimumSpendYuan) * 100),
        spaceId: newTable.spaceId,
      });
      setActionResult({ action: "bar_table_create", status: "created", result });
      setTableCreateError("");
      setNewTable((prev) => ({ ...prev, tableName: "", spaceId: "" }));
      setTableCreateOpen(false);
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "新建卡座失败";
      setTableCreateError(message);
      setGlobalError(message);
      setActionResult({ action: "bar_table_create", status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 第十八批 C 段第 15 条（BSM L1468）：店长复核后恢复经手员工的代订权限。
  async function restoreStaffBooking(id: string) {
    setSubmitting(true);
    setGlobalError(null);
    try {
      const result = await api.post(`/api/v1/bar/staff-booking-suspensions/${encodeURIComponent(id)}/restore`, {});
      setActionResult({ action: "bar_staff_booking_restored", status: "restored", result });
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "恢复代订权限失败";
      setGlobalError(message);
      setActionResult({ action: "bar_staff_booking_restored", status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 新建订台（代客）：order_source 由后端自动置为 staff（代客下单）。最晚到店时间必填（BSM 第 1062 行）；
  // 客人手机号必填（操作员裁决第十三批第 7 条：员工代订必须录入客人手机号，查到会员且受限就拒绝，查不到会员的照常代订）。
  function validateNewReservation() {
    if (!newReservation.barId.trim()) return fail("新建订台请填写所属酒吧。");
    if (!newReservation.tableId.trim()) return fail("新建订台请填写卡座编号。");
    const count = Number(newReservation.guestCount);
    if (!Number.isFinite(count) || count <= 0) return fail("订台人数必须大于 0。");
    if (!newReservation.customerPhone.trim()) return fail("代客订台请填写客人手机号。");
    // 与后端同口径：去掉空格、横线后须为 11 位手机号，否则查不到会员而误放行受限客人。
    if (!/^1\d{10}$/.test(normalizedPhone(newReservation.customerPhone))) return fail("客人手机号须为 11 位手机号（可带空格或横线）。");
    if (!newReservation.latestArrivalAt) return fail("每笔订台都须填写最晚到店时间。");
    setBarError("");
    return true;
  }

  async function createReservation() {
    if (!validateNewReservation()) return;
    setSubmitting(true);
    setGlobalError(null);
    try {
      const request = {
        barId: newReservation.barId.trim(),
        tableId: newReservation.tableId.trim(),
        guestCount: Number(newReservation.guestCount),
        salespersonUserId: newReservation.salespersonUserId.trim() || undefined,
        customerPhone: normalizedPhone(newReservation.customerPhone),
        latestArrivalAt: localDateTimeToUtc(newReservation.latestArrivalAt),
      };
      // M725-F02：订台时间在这次订台第一次提交时取一次，订成功之前同样的内容都沿用（切页回来、中间订过别的卡座也一样）——
      // 没拿到结果再点时请求内容逐字不变，客户端才认得出是同一次操作、沿用首发的提交编号，不会再订一笔。
      const operation = ["bar-reservation", request];
      const result = await api.post("/api/v1/bar/reservations", { ...request, reservationTime: firstSubmitTime(operation) });
      forgetSubmitTime(operation);
      setActionResult({ action: "bar_reservation_create", status: "created", result });
      setBarError("");
      setNewReservation((prev) => ({ ...prev, tableId: "" }));
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "新建订台失败";
      setBarError(message);
      setGlobalError(message);
      setActionResult({ action: "bar_reservation_create", status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 开台：为选定卡座新建开台会话（可选带销售/服务员）。营业日由服务端按开台时点所属酒吧营业日确定（ENUM:187）。
  function validateNewSession() {
    if (!newSession.barId.trim()) return fail("开台请填写所属酒吧。");
    if (!newSession.tableId.trim()) return fail("开台请填写卡座编号。");
    const count = Number(newSession.guestCount);
    if (!Number.isFinite(count) || count <= 0) return fail("开台人数必须大于 0。");
    // 第十八批 GK 段 1216-R2（BSM:1021「以上都不命中的直接到店……此时现场可人工补选营销带客」）：没订台的先凭手机号查当天已核销的门票，才能补选销售。
    if (!newSession.reservationId.trim()) {
      const phone = normalizedPhone(newSession.customerPhone);
      if (!phone && newSession.salesStaffId.trim()) return fail("补选销售前须填客人手机号，先按当天已核销的门票判客人来源。");
      if (phone && !/^1\d{10}$/.test(phone)) return fail("客人手机号须为 11 位手机号（可带空格或横线）。");
    }
    setBarError("");
    return true;
  }

  async function createSession() {
    if (!validateNewSession()) return;
    setSubmitting(true);
    setFirstOrderId("");
    setGlobalError(null);
    try {
      const result = await api.post<BarTableSessionRow>("/api/v1/bar/table-sessions", {
        barId: newSession.barId.trim(),
        tableId: newSession.tableId.trim(),
        // ROOT-03-R19（ENUM 第 100 行「已预留只能经取消订台、超时释放、到店开台三条路径退出」）：客人到店开台带上该台位的订台号，占台随即退出。
        reservationId: newSession.reservationId.trim() || undefined,
        guestCount: Number(newSession.guestCount),
        // 第十八批 I 段 86-R2（BSM 第 1021 行）：带订台开台的销售按订台带出，现场补选销售只限直接到店（订台号为空）。
        salesStaffId: newSession.reservationId.trim() ? undefined : newSession.salesStaffId.trim() || undefined,
        customerPhone: newSession.reservationId.trim() ? undefined : normalizedPhone(newSession.customerPhone) || undefined,
        serviceStaffId: newSession.serviceStaffId.trim() || undefined,
        // 739-R4：首单与开台一次提交，后端同一事务成单、不达标整笔不开台。
        items: firstOrder.items.length ? firstOrder.items : undefined,
      });
      setActionResult({ action: "bar_table_session_create", status: "opened", result });
      setBarError("");
      setFirstOrderId(result.firstOrderId ?? "");
      setNewSession((p) => ({ ...p, tableId: "", reservationId: "", customerPhone: "" }));
      setFirstOrder({ items: [], amountCent: 0 });
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "开台失败";
      setBarError(message);
      setGlobalError(message);
      setActionResult({ action: "bar_table_session_create", status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 第十八批 AK 段第 230 条 230-R2（BSM:1058「店长及以上可人工取消预留，必须填原因并留痕。」）：取消选中的已预订订台，原因必填（空则不弹确认、不发请求）。
  function validateCancelReservation() {
    if (!cancelReason.trim()) return fail("取消订台须填写原因。");
    setBarError("");
    return true;
  }

  async function cancelReservation(reservationId: string) {
    setSubmitting(true);
    setGlobalError(null);
    try {
      const result = await api.post(`/api/v1/bar/reservations/${encodeURIComponent(reservationId)}/cancel`, { reason: cancelReason.trim() });
      setActionResult({ action: "bar_reservation_cancelled", status: "cancelled", reservationId, result });
      setBarError("");
      setCancelReason("");
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "取消订台失败";
      setBarError(message);
      setGlobalError(message);
      setActionResult({ action: "bar_reservation_cancelled", status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 邀请函签发/吊销前置校验：未选订台则不弹二次确认、不发请求（与 runInvitationAction 内守卫同口径）。
  function requireSelectedReservation(): boolean {
    if (!selectedReservation?.id) {
      setBarError("请先在预定列表中选择订台。");
      return false;
    }
    return true;
  }

  // V155 订卡邀请函：签发 / 吊销（staff）+ 门口入场核验（复用 guest_checkin 权限）。
  async function runInvitationAction(kind: "issue" | "revoke" | "entry") {
    if (!selectedReservation?.id) {
      setBarError("请先在预定列表中选择订台。");
      return;
    }
    if (kind === "entry" && !invitationMemberId.trim()) {
      setBarError("入场核验请扫描或粘贴客人出示的本人动态入场码。");
      return;
    }
    setSubmitting(true);
    setGlobalError(null);
    try {
      const reservationId = selectedReservation.id;
      const barId = selectedReservation.barId ?? selectedTable?.barId ?? "bar-main";
      const path = kind === "issue"
        ? `/api/v1/bar/reservations/${encodeURIComponent(reservationId)}/invitation`
        : kind === "revoke"
          ? `/api/v1/bar/reservations/${encodeURIComponent(reservationId)}/invitation/revoke`
          : `/api/v1/bar/reservations/${encodeURIComponent(reservationId)}/invitation/entry-verify`;
      const body = kind === "entry"
        ? { credentialPayload: invitationMemberId.trim(), pointId: barId, businessContext: { barId } }
        : {};
      const result = await api.post(path, body);
      setActionResult({ action: `bar_invitation_${kind}`, reservationId, result });
      setBarError("");
      await reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "邀请函操作失败";
      setBarError(message);
      setGlobalError(message);
      setActionResult({ action: `bar_invitation_${kind}`, status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }

  // 第十八批 R 段 152-R4（裁决 34「销售可以通过微信等发送邀请函」）：已签发的订台生成客人深链（与客人 App 开卡人转发同一格式）。
  const invitationLink = selectedReservation?.invitationStatus === "active"
    ? buildCustomerLink(customerLinkHost(), "invitation", {
        token: selectedReservation.invitationToken ?? "",
        sig: selectedReservation.invitationSignature ?? "",
        table_id: selectedReservation.tableId ?? "",
        capacity: String(selectedReservation.invitationCapacity ?? ""),
      })
    : null;
  // 第十八批 S 段 174-R1：散台固定桌台码就是客人深链（BSM:585「保持固定即可」、BSM:1025「客人扫描桌台二维码即可自助点单」）。
  const tableQrLink = qrTableId ? buildCustomerLink(customerLinkHost(), "table", { table_id: qrTableId }) : null;

  async function copyInvitationLink(link: string) {
    try {
      await navigator.clipboard.writeText(link);
      setInvitationCopyNotice({ link, text: "已复制，可通过微信等发给订台客人" });
    } catch {
      setInvitationCopyNotice({ link, text: "复制失败，请手动选中上方链接复制" });
    }
  }

  const pagedSessions = usePagedRows(sessions, 10);
  const pagedReservations = usePagedRows(reservations, 10);

  return (
    <section data-testid="bar-table-sessions-page">
      {focusObjectId && (
        <div className="admin-state" data-testid="bar-table-sessions-focus">已从下钻定位到桌位：{focusObjectId}</div>
      )}
      <AdminPageHeader title="卡座与订台" description="卡座只免预定卡座所在酒吧、限定人数入场；转卡、合并必须受结账与审批约束。" />
      <BarServiceResponsibilityPanel api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult} session={selectedSession} onChanged={reload} />
      {/* 第十八批 F 段第 14 条 14-R7（BSM:1642、BSM:1021）：本场销售归属与人工补录并列。 */}
      <BarSalesBackfillPanel api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult} session={selectedSession}
        reservation={reservations.find((row) => row.id === selectedSession?.reservationId)} onChanged={reload} />

      {/* 从零起单入口：即便零数据也常驻可见（放在空态短路之外），支持新建卡座 / 新建订台（代客）/ 开台。 */}
      <h3>从零起单</h3>
      <div className="admin-form-row" data-testid="bar-create-table-form">
        <PermissionButton permissionsState={effectivePermissions} permissions={[BAR_TABLE_MANAGE_PERMISSION]} disabled={submitting} onClick={() => { setTableCreateError(""); setTableCreateOpen(true); }} data-testid="bar-new-table-open">＋ 新建卡座</PermissionButton>
        <span className="admin-muted-action">卡座为配置主数据：填可进人数，低消按元填。</span>
      </div>
      <GuidedFlowModal
        open={tableCreateOpen}
        title="新建卡座"
        testId="bar-new-table-guided"
        submitTestId="bar-new-table-submit"
        submitLabel="新建卡座"
        submitting={submitting}
        error={tableCreateError || undefined}
        onClose={() => setTableCreateOpen(false)}
        onSubmit={() => void createTable()}
        steps={[
          {
            title: "卡座信息",
            description: "填写所属酒吧、卡座名称与所属空间。",
            validate: () => {
              if (!newTable.barId.trim()) return "新建卡座请填写所属酒吧。";
              if (!newTable.tableName.trim()) return "新建卡座请填写卡座名称。";
              if (!newTable.spaceId) return "新建卡座请选择所属空间。";
              return null;
            },
            content: (
              <>
                <label>所属酒吧<BarVenueSelect api={api} testId="bar-new-table-bar" value={newTable.barId} onChange={(v) => setNewTable((p) => ({ ...p, barId: v, spaceId: p.barId === v ? p.spaceId : "" }))} autoSelectFirst setGlobalError={setGlobalError} merchantId={user.merchantId} /></label>
                <label>卡座名称<input data-testid="bar-new-table-name" value={newTable.tableName} onChange={(event) => setNewTable((p) => ({ ...p, tableName: event.target.value }))} placeholder="如 包厢-01" /></label>
                <label>桌台类型
                  <select data-testid="bar-new-table-type" aria-label="桌台类型" value={newTable.tableType} onChange={(event) => setNewTable((p) => ({ ...p, tableType: event.target.value }))}>
                    <option value="card_seat">卡座（出品走接单→制作→备好→送达流转）</option>
                    <option value="vip">包厢（同卡座流转）</option>
                    <option value="bar_counter">吧台位（直点即点即取，不走出品流转）</option>
                    <option value="loose_table">散台（客人扫码点单、下单即付款，不收服务费）</option>
                  </select>
                </label>
                <label>所属空间
                  <select data-testid="bar-new-table-space" aria-label="所属空间" value={newTable.spaceId} onChange={(event) => setNewTable((p) => ({ ...p, spaceId: event.target.value }))}>
                    <option value="">请选择所属空间</option>
                    {tableSpaceOptions.map((option) => <option key={option.id} value={option.id}>{option.spaceName ?? option.id}</option>)}
                  </select>
                </label>
              </>
            ),
          },
          {
            title: "容量与低消",
            description: "填写可进人数与低消金额。",
            validate: () => newTableValidationMessage(),
            content: (
              <>
                <label>可进人数<input data-testid="bar-new-table-capacity" type="number" min={1} value={newTable.capacity} onChange={(event) => setNewTable((p) => ({ ...p, capacity: event.target.value }))} placeholder="容量" /></label>
                <label>低消（元）<input data-testid="bar-new-table-spend" type="number" min={0} value={newTable.minimumSpendYuan} onChange={(event) => setNewTable((p) => ({ ...p, minimumSpendYuan: event.target.value }))} placeholder="低消" /></label>
              </>
            ),
          },
        ]}
        summary={[
          { label: "所属酒吧", value: newTable.barId.trim() || "未填写" },
          { label: "卡座名称", value: newTable.tableName.trim() || "未填写" },
          { label: "桌台类型", value: newTable.tableType === "bar_counter" ? "吧台位（不走出品流转）" : newTable.tableType === "vip" ? "包厢" : newTable.tableType === "loose_table" ? "散台（扫码点单）" : "卡座" },
          { label: "所属空间", value: tableSpaceOptions.find((option) => option.id === newTable.spaceId)?.spaceName ?? (newTable.spaceId || "未选择") },
          { label: "可进人数", value: newTable.capacity.trim() || "未填写" },
          { label: "低消（元）", value: newTable.minimumSpendYuan.trim() || "0" },
        ]}
      />
      <div className="admin-form-row" data-testid="bar-create-reservation-form">
        <label>所属酒吧<BarVenueSelect api={api} testId="bar-new-reservation-bar" value={newReservation.barId} onChange={(v) => setNewReservation((p) => ({ ...p, barId: v }))} autoSelectFirst setGlobalError={setGlobalError} merchantId={user.merchantId} /></label>
        <label>卡座编号<input data-testid="bar-new-reservation-table" value={newReservation.tableId} onChange={(event) => setNewReservation((p) => ({ ...p, tableId: event.target.value }))} placeholder="要订的卡座编号" /></label>
        <label>人数<input data-testid="bar-new-reservation-guests" type="number" min={1} value={newReservation.guestCount} onChange={(event) => setNewReservation((p) => ({ ...p, guestCount: event.target.value }))} placeholder="人数" /></label>
        <label>销售员（选填）<input data-testid="bar-new-reservation-sales" value={newReservation.salespersonUserId} onChange={(event) => setNewReservation((p) => ({ ...p, salespersonUserId: event.target.value }))} placeholder="销售员编号" /></label>
        <label>客人手机号<input data-testid="bar-new-reservation-phone" type="tel" value={newReservation.customerPhone} onChange={(event) => setNewReservation((p) => ({ ...p, customerPhone: event.target.value }))} placeholder="必填，用于核对会员是否受限" /></label>
        <label>最晚到店时间<input data-testid="bar-new-reservation-latest" type="datetime-local" value={newReservation.latestArrivalAt} onChange={(event) => setNewReservation((p) => ({ ...p, latestArrivalAt: event.target.value }))} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={[BAR_RESERVATION_CREATE_PERMISSION]} disabled={submitting} onClick={() => void createReservation()} data-testid="bar-new-reservation-submit">新建订台（代客）</PermissionButton>
      </div>
      <div className="admin-form-row" data-testid="bar-create-session-form">
        <label>所属酒吧<BarVenueSelect api={api} testId="bar-new-session-bar" value={newSession.barId} onChange={(v) => setNewSession((p) => ({ ...p, barId: v }))} autoSelectFirst setGlobalError={setGlobalError} merchantId={user.merchantId} /></label>
        <label>卡座编号<input data-testid="bar-new-session-table" value={newSession.tableId} onChange={(event) => pickSessionTable(event.target.value)} placeholder="要开台的卡座编号" /></label>
        <label>订台号（有预订必填）<input data-testid="bar-new-session-reservation" value={newSession.reservationId} onChange={(event) => setNewSession((p) => ({ ...p, reservationId: event.target.value }))} placeholder="客人到店开台填该台位的订台号" /></label>
        <label>人数<input data-testid="bar-new-session-guests" type="number" min={1} value={newSession.guestCount} onChange={(event) => setNewSession((p) => ({ ...p, guestCount: event.target.value }))} placeholder="人数" /></label>
        {newSession.reservationId.trim()
          ? <span data-testid="bar-new-session-sales-from-reservation">销售：按订台带出</span>
          : <>
            <label>客人手机号（补选销售须填）<input data-testid="bar-new-session-phone" type="tel" value={newSession.customerPhone} onChange={(event) => setNewSession((p) => ({ ...p, customerPhone: event.target.value }))} placeholder="按当天已核销的门票判客人来源" /></label>
            <label>销售（选填）<input data-testid="bar-new-session-sales" value={newSession.salesStaffId} onChange={(event) => setNewSession((p) => ({ ...p, salesStaffId: event.target.value }))} placeholder="销售编号" /></label>
          </>}
        {/* 第十八批 I 段 86-R3（BSM 第 1077 行「主责服务提供人按当日该场次排班指派到该卡座」）：卡座不填由服务端按排班指派。 */}
        <label>服务员（不填按排班自动指派；当班多人时填其一）<input data-testid="bar-new-session-service" value={newSession.serviceStaffId} onChange={(event) => setNewSession((p) => ({ ...p, serviceStaffId: event.target.value }))} placeholder="服务员编号" /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={firstOrder.items.length ? [BAR_SESSION_CREATE_PERMISSION, BAR_ORDER_CREATE_PERMISSION] : [BAR_SESSION_CREATE_PERMISSION]} disabled={submitting || belowMinimum} disabledHint={belowMinimum ? "首单还没达到本台最低消费" : undefined} onClick={() => void createSession()} data-testid="bar-new-session-submit">开台</PermissionButton>
      </div>
      {openTable ? <BarOpenFirstOrder key={openTable.id} api={api} barId={openTable.barId ?? newSession.barId} minConsumptionCent={openTable.minConsumptionCent ?? 0} onChange={setFirstOrder} /> : null}
      {firstOrderId ? <p data-testid="bar-first-order-done">已开台并提交首单，<TraceLink navigateTo={navigateTo} pageId="ADM-BAR-002" objectId={firstOrderId}>去订单页收款</TraceLink></p> : null}
      {barError ? <div data-testid="bar-create-error" className="admin-inline-error">{barError}</div> : null}

      <AdminDataState loading={loading} error={error} empty={tables.length === 0 && reservations.length === 0 && sessions.length === 0} onRetry={reload}>
        <div className="admin-form-row">
          {/* 第十八批 P 段第 135 条：删按人数「登记入场」，卡座免通票入场只走下方门口入场核验本人动态入场码（BSM:1036「到店出示本人的动态入场码核验入场」、ENUM:36「不存在免核销入场的情形」）。 */}
          <label>转/合/拆原因<input data-testid="bar-session-reason" value={actionReason} onChange={(event) => setActionReason(event.target.value)} placeholder="必填，留痕用" /></label>
          <label>目标卡座<input data-testid="bar-transfer-target-table" value={targetTableId} onChange={(event) => setTargetTableId(event.target.value)} placeholder="转入的卡座编号" /></label>
          <label>目标卡座当班接手人<input data-testid="bar-transfer-target-staff" aria-label="目标卡座当班接手人" value={targetServiceStaffId} onChange={event => setTargetServiceStaffId(event.target.value)} placeholder="真实接手员工账号" /></label>
          <p>按目标工作点位已发布的排班或真实顶班记录核实接手人；原台服务责任截至实际转台时刻。</p>
          <HighRiskConfirm label="转卡" impact="将把选中开台会话转移到目标卡座，达到本酒吧转台次数上限时须主管审批。" disabled={submitting} precheck={() => validateSessionAction("transfer")} onConfirm={() => void runSessionAction("transfer")} permissionsState={effectivePermissions} permissions={[BAR_TRANSFER_PERMISSION]} data-testid="bar-transfer-submit" />
          {/* 第十八批 AB 段第 190 条 190-R3（BSM:1079「撤销转台……按转台前快照恢复原台位、邀请关系、成员归属、可邀请人数、最低消费额和消费进度，并完整留痕」）：原因取「转/合/拆原因」框。 */}
          <HighRiskConfirm label="撤销最近一次转台" impact="将把选中会话按转台前快照退回原台位，低消、可邀请人数与服务人一并恢复；转台后已有点单、付款、退款或邀请、成员变化，或原台已被占用时不能撤销。" disabled={submitting} precheck={() => validateSessionAction("transfer_undo")} onConfirm={() => void runSessionAction("transfer_undo")} permissionsState={effectivePermissions} permissions={[BAR_TRANSFER_PERMISSION]} data-testid="bar-transfer-undo-submit" />
          <label>合并目标会话<input data-testid="bar-merge-target-session" value={mergedSessionId} onChange={(event) => setMergedSessionId(event.target.value)} placeholder="被并入的会话编号" /></label>
          <HighRiskConfirm label="合并" impact="将把选中会话与目标会话合并，账单和责任链必须留痕。" disabled={submitting} precheck={() => validateSessionAction("merge")} onConfirm={() => void runSessionAction("merge")} permissionsState={effectivePermissions} permissions={[BAR_MERGE_PERMISSION]} data-testid="bar-merge-submit" />
        </div>
        <div className="admin-form-row" data-testid="bar-split-form">
          <label>拆台方式
            <select data-testid="bar-split-mode" aria-label="拆台方式" value={splitMode} onChange={(event) => setSplitMode(event.target.value as "last_merge" | "single" | "all")}>
              <option value="last_merge">按最近一次并台拆回两侧</option>
              <option value="single">任选一张原台单独拆出</option>
              <option value="all">一次全部拆开</option>
            </select>
          </label>
          {splitMode === "single" ? <label>拆出的原台会话<input data-testid="bar-split-session" value={splitSessionId} onChange={(event) => setSplitSessionId(event.target.value)} placeholder="要单独拆出的原台会话编号" /></label> : null}
          <label>订单归属（每行 订单编号=会话编号）<textarea data-testid="bar-split-assignments" value={splitAssignments} onChange={(event) => setSplitAssignments(event.target.value)} placeholder="并台期间无法自动确认归属的订单，须先人工明确归属" rows={2} /></label>
          <label>邀请归属（每行 订台编号=会话编号）<textarea data-testid="bar-split-invitation-assignments" value={splitInvitationAssignments} onChange={(event) => setSplitInvitationAssignments(event.target.value)} rows={2} /></label>
          <label>成员归属（每行 成员编号=会话编号）<textarea data-testid="bar-split-member-assignments" value={splitMemberAssignments} onChange={(event) => setSplitMemberAssignments(event.target.value)} rows={2} /></label>
          <p>并台前及并台期间已发生的每笔消费按实际订单归属重新汇总到拆出的原台或剩余合并台；无法确认归属的订单须先在此明确，未完成前不得拆台。拆出的原台恢复其并入前的低消，低消不足不阻断。并台期间新发出的邀请及其已接受、已入场成员，首次拆台前须在此逐一分配到当前合并台的某一张原台（开卡人不用分），未分配完不得拆台。</p>
          <HighRiskConfirm label="拆台" impact="将把选中合并台组按所选方式拆开，拆出台位保持已开台、各自独立计账，并按各结果台组重判定金。" disabled={submitting} precheck={() => validateSessionAction("split")} onConfirm={() => void runSessionAction("split")} permissionsState={effectivePermissions} permissions={[BAR_SPLIT_PERMISSION]} data-testid="bar-split-submit" />
        </div>
        {barError ? <div data-testid="bar-checkin-error" className="admin-inline-error">{barError}</div> : null}

        <h3>订卡邀请函</h3>
        <p className="admin-muted-action">客人自助订卡、员工代订或一体机订台后，由酒吧员工在此确认并签发；员工代订与一体机订台签发后复制邀请链接（或出示二维码），由销售通过微信等发给订台客人，客人打开后选「我是订台人」（订台归到名下，成为开卡人）或「我是参与者」（占一个名额）；门口核验本人动态入场码。</p>
        <div className="admin-form-row">
          <HighRiskConfirm label="确认并签发" impact="确认选中订台有效并签发订卡邀请函，开卡人可在 App/小程序查看并转发给朋友占用入场名额。" disabled={submitting} precheck={() => requireSelectedReservation()} onConfirm={() => void runInvitationAction("issue")} permissionsState={effectivePermissions} permissions={[BAR_INVITATION_PERMISSION]} irreversible={false} data-testid="bar-invitation-issue" />
          <HighRiskConfirm label="吊销邀请函" impact="将吊销选中订台的邀请函，已转发链接立即失效、未入场的朋友名额被收回。" disabled={submitting} precheck={() => requireSelectedReservation()} onConfirm={() => void runInvitationAction("revoke")} permissionsState={effectivePermissions} permissions={[BAR_INVITATION_PERMISSION]} data-testid="bar-invitation-revoke" />
          <input data-testid="bar-invitation-member" aria-label="本人动态入场码" value={invitationMemberId} onChange={(event) => setInvitationMemberId(event.target.value)} placeholder="请出示本人动态入场码（扫码或粘贴）" />
          <PermissionButton permissionsState={effectivePermissions} permissions={[BAR_CHECKIN_PERMISSION]} disabled={submitting} onClick={() => void runInvitationAction("entry")} data-testid="bar-invitation-entry">门口入场核验</PermissionButton>
        </div>
        {invitationLink ? (
          <div className="admin-state" data-testid="bar-invitation-share">
            <p>{tables.find((table) => table.id === selectedReservation?.tableId)?.tableName ?? selectedReservation?.tableId} · 可进 {selectedReservation?.invitationCapacity} 人</p>
            <QRCodeSVG value={invitationLink} size={180} level="M" title="订卡邀请函二维码" />
            <p data-testid="bar-invitation-link">{invitationLink}</p>
            <button type="button" data-testid="bar-invitation-copy" onClick={() => void copyInvitationLink(invitationLink)}>复制邀请链接</button>
            {invitationCopyNotice?.link === invitationLink ? <span className="admin-muted-action">{invitationCopyNotice.text}</span> : null}
          </div>
        ) : (
          <p className="admin-muted-action">签发后可在此复制邀请链接</p>
        )}

        <h3>开台会话</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="bar-table-sessions-table">
            <thead><tr><th>选择</th><th>会话</th><th>卡座</th><th>人数</th><th>状态</th><th>版本</th><th>详情</th></tr></thead>
            <tbody>{sessions.length === 0 ? (
              <tr><td colSpan={7} className="admin-muted-action">暂无开台会话</td></tr>
            ) : pagedSessions.pageRows.map((row) => (
              <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`bar-session-row-${row.id}`}
                onClick={() => openSessionDetail(row)}
                onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openSessionDetail(row); } }}>
                <td onClick={(event) => event.stopPropagation()}><input type="radio" aria-label={`选择会话 ${row.id}`} data-testid={`bar-session-select-${row.id}`} checked={(selectedSession?.id ?? "") === row.id} onChange={() => setSelectedSessionId(row.id)} /></td>
                <td>{row.id}</td>
                <td>{row.tableId ?? "-"}</td>
                <td>{row.guestCount ?? "-"}</td>
                <td>{formatBusinessStatus(row.status)}</td>
                <td>{row.sessionVersion ?? "-"}</td>
              <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看开台会话详情" onClick={(event) => { event.stopPropagation(); openSessionDetail(row); }}>查看详情</button></td></tr>
            ))}</tbody>
          </table>
          <TablePager testid="bar-sessions-pager" page={pagedSessions.page} pageCount={pagedSessions.pageCount} total={pagedSessions.total} onPrev={pagedSessions.prev} onNext={pagedSessions.next} />
        </div>

        <h3>订台预定</h3>
        <label><input type="checkbox" data-testid="bar-reservations-include-archived" checked={includeArchivedReservations} onChange={(event) => { includeArchivedReservationsRef.current = event.target.checked; setIncludeArchivedReservations(event.target.checked); void reload(); }} />显示已存档订台</label>
        {/* 第十八批 AK 段第 230 条 230-R2（BSM:1058）：选中行为已预订、且持人工取消订台权限才出现；741-R6：已开台（占台已退出）的不再出现。 */}
        {selectedReservation?.status === "reserved" && selectedReservation.holdStatus !== "released" ? (
          <Can permissionsState={effectivePermissions} permissions={[BAR_RESERVATION_CANCEL_PERMISSION]}>
            <div className="admin-form-row" data-testid="bar-reservation-cancel-form">
              <span>选中订台：{selectedReservation.id}（卡座 {selectedReservation.tableId ?? "—"}）</span>
              <label>取消原因<input data-testid="bar-reservation-cancel-reason" value={cancelReason} onChange={(event) => setCancelReason(event.target.value)} placeholder="必填，留痕用" /></label>
              <HighRiskConfirm label="取消订台" impact={`将取消订台 ${selectedReservation.id} 并释放所占台位，邀请函随即失效，定金按本酒吧取消规则处理。`} disabled={submitting} precheck={() => validateCancelReservation()} onConfirm={() => void cancelReservation(selectedReservation.id)} permissionsState={effectivePermissions} permissions={[BAR_RESERVATION_CANCEL_PERMISSION]} data-testid="bar-reservation-cancel-submit" />
            </div>
          </Can>
        ) : null}
        {reservationNotice ? (
          <div className="admin-state" data-testid="bar-reservations-degraded">{reservationNotice}</div>
        ) : (
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="bar-reservations-table">
            <thead><tr><th>选择</th><th>预定号</th><th>卡座</th><th>人数</th><th>订台备注</th><th>定金状态</th><th>状态</th><th>到店时间</th><th>释放原因</th><th>操作</th><th>详情</th></tr></thead>
            <tbody>{reservations.length === 0 ? (
              <tr><td colSpan={11} className="admin-muted-action">暂无订台预定</td></tr>
            ) : pagedReservations.pageRows.map((row) => (
              <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`bar-reservation-row-${row.id}`}
                onClick={() => openReservationDetail(row)}
                onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openReservationDetail(row); } }}>
                <td onClick={(event) => event.stopPropagation()}><input type="radio" aria-label={`选择预定 ${row.id}`} data-testid={`bar-reservation-select-${row.id}`} checked={(selectedReservation?.id ?? "") === row.id} onChange={() => setSelectedId(row.id)} /></td>
                <td>{row.id}</td>
                <td>{row.tableId ?? "-"}</td>
                <td>{row.guestCount ?? "-"}</td>
                <td>{row.remark ?? "-"}</td>
                <td>{formatBusinessStatus(row.depositStatus)}</td>
                <td>{reservationArchiveLabel(row) ?? formatBusinessStatus(row.status)}</td>
                <td>{cnDate(row.arrivedAt)}</td>
                <td>{holdReleaseReasonLabel(row)}</td>
                <td onClick={(event) => event.stopPropagation()}><BarReservationLifecycleActions api={api} user={user} effectivePermissions={effectivePermissions} setActionResult={setActionResult} setGlobalError={setGlobalError} row={row} onChanged={reload} /></td>
              <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看订台预定详情" onClick={(event) => { event.stopPropagation(); openReservationDetail(row); }}>查看详情</button></td></tr>
            ))}</tbody>
          </table>
          <TablePager testid="bar-reservations-pager" page={pagedReservations.page} pageCount={pagedReservations.pageCount} total={pagedReservations.total} onPrev={pagedReservations.prev} onNext={pagedReservations.next} />
        </div>
        )}

        <BarInvitationEntryReviewPanel api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult} setGlobalError={setGlobalError} />

        <h3>卡座</h3>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="bar-tables-table">
            <thead><tr><th>卡座</th><th>容量</th><th>状态</th><th>待清台</th><th>操作</th><th>详情</th></tr></thead>
            <tbody>{tables.map((row) => <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`bar-table-row-${row.id}`} onClick={() => openTableDetail(row)} onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openTableDetail(row); } }}><td>{row.tableCode ?? row.tableName}</td><td>{row.capacity ?? row.guestLimit} 人</td><td>{row.heldReservationId ? <span data-testid={`bar-table-held-${row.id}`}>已预留 · 订台号 {row.heldReservationId}</span> : tableStatusLabel(row)}</td>
              <td onClick={(event) => event.stopPropagation()}>{row.status === "pending_clear" ? <>
                <span className={row.pendingClearOverdue ? "admin-inline-error" : undefined}>{row.pendingClearOverdue ? "已超时，请提醒当班主管" : "清理中"}{row.pendingClearSince ? ` · ${cnDate(row.pendingClearSince)} 起` : ""}</span>
                <PermissionButton permissionsState={effectivePermissions} permissions={[BAR_TABLE_OPEN_CLOSE_PERMISSION]} disabled={submitting} onClick={() => void clearTable(row)} data-testid={`bar-table-clear-${row.id}`}>登记恢复空闲</PermissionButton>
              </> : "—"}</td>
              <td onClick={(event) => event.stopPropagation()}>{(row.status === "active" && !row.heldReservationId) || row.status === "disabled"
                ? <PermissionButton permissionsState={effectivePermissions} permissions={[BAR_TABLE_DISABLE_PERMISSION]} disabled={submitting} onClick={() => void changeTableStatus(row, row.status === "active")} data-testid={`bar-table-${row.status === "active" ? "disable" : "enable"}-${row.id}`}>{row.status === "active" ? "停用" : "恢复"}</PermissionButton>
                : null}
                {/* 第十八批 AK 段第 226 条 226-R2：空闲、待清台行「登记异常」，异常行「确认恢复」。 */}
                {(row.status === "active" && !row.heldReservationId) || row.status === "pending_clear"
                  ? <PermissionButton permissionsState={effectivePermissions} permissions={[BAR_TABLE_OPEN_CLOSE_PERMISSION]} disabled={submitting} onClick={() => void changeTableAbnormal(row, true)} data-testid={`bar-table-abnormal-mark-${row.id}`}>登记异常</PermissionButton>
                  : row.status === "abnormal"
                    ? <PermissionButton permissionsState={effectivePermissions} permissions={[BAR_TABLE_OPEN_CLOSE_PERMISSION]} disabled={submitting} onClick={() => void changeTableAbnormal(row, false)} data-testid={`bar-table-abnormal-resolve-${row.id}`}>确认恢复</PermissionButton>
                    : row.status === "disabled" ? null : "—"}</td>
              <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看卡座详情" onClick={(event) => { event.stopPropagation(); openTableDetail(row); }}>查看详情</button>
                {row.tableType === "loose_table" ? <button type="button" className="admin-row-detail-btn" data-testid={`bar-table-qr-${row.id}`} onClick={(event) => { event.stopPropagation(); setQrTableId(qrTableId === row.id ? "" : row.id); }}>桌台二维码</button> : null}</td></tr>)}</tbody>
          </table>
        </div>
        {tableQrLink ? (
          <div className="admin-state" data-testid="bar-table-qr-panel">
            <p>散台固定桌台码（打印贴在桌上，码不变；客人扫码进入本桌点单页，须服务员先开台）</p>
            <QRCodeSVG value={tableQrLink} size={180} level="M" />
            <p data-testid="bar-table-qr-value">{tableQrLink}</p>
          </div>
        ) : null}
      </AdminDataState>
      <BarDepositRulesSection api={api} user={user} setGlobalError={setGlobalError} effectivePermissions={effectivePermissions} />
      {canRestoreStaffBooking ? (
        <>
          <h3>代订权限停用</h3>
          <p className="admin-muted-action">经手员工本自然月代订的爽约率超过本酒吧配置的上限时，系统自动停用其代订权限；店长复核后在此恢复。</p>
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="bar-staff-booking-suspensions-table">
              <thead><tr><th>经手员工</th><th>统计月份</th><th>爽约/代订（笔）</th><th>爽约率上限</th><th>停用时间</th><th>操作</th></tr></thead>
              <tbody>{suspensions.length === 0 ? (
                <tr><td colSpan={6} className="admin-muted-action">暂无代订权限停用中的员工</td></tr>
              ) : suspensions.map((row) => (
                <tr key={row.id} data-testid={`bar-staff-booking-suspension-${row.id}`}>
                  <td>{row.staffUserId}</td>
                  <td>{row.statMonth}</td>
                  <td>{row.noShowCount}/{row.bookingCount}</td>
                  <td>{row.limitPct}%</td>
                  <td>{cnDate(row.suspendedAt)}</td>
                  <td><HighRiskConfirm label="复核恢复" impact={`将恢复员工 ${row.staffUserId} 的代订权限。`} disabled={submitting} onConfirm={() => void restoreStaffBooking(row.id)} permissionsState={effectivePermissions} permissions={[BAR_STAFF_BOOKING_RESTORE_PERMISSION]} irreversible={false} data-testid={`bar-staff-booking-restore-${row.id}`} /></td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        </>
      ) : null}
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </section>
  );
}
