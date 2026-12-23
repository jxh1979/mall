// 文件版本：V0.02
import { RowActions, type RowAction } from "../components/RowActions";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import type { AdminPageProps, BarReservationRow } from "../types";

const MANAGE = ["bar.reservation.manage"];
const APPROVE = ["bar.reservation.approve"];

/** 状态列：删除审批中、已存档时显示存档状态，否则返回 null 由页面显示业务状态。 */
export function reservationArchiveLabel(row: BarReservationRow): string | null {
  if (row.deleteStatus === "pending") return "待审批删除";
  if (row.archivedAt) return "已存档";
  return null;
}

/** 第十八批 EI 段第 740 条 740-R3：台位超时释放的单独原因（到店未达最低消费）。 */
export function holdReleaseReasonLabel(row: BarReservationRow): string {
  return KEY_VALUE_LABELS.hold_release_reason?.[row.holdReleaseReason ?? ""] ?? "—";
}

type Props = Pick<AdminPageProps, "api" | "user" | "effectivePermissions" | "setActionResult" | "setGlobalError"> & {
  row: BarReservationRow;
  onChanged: () => unknown;
};

/**
 * 第十八批 AU 段第 265 条 265-R2（BSM:577「卡座预订这类业务记录，现在也支持存档、以及审批后删除」「存档及删除都需要填写理由」
 * 「删除一律须由具备最高权限的人审批通过后执行……持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；BSM:569「想恢复点「取消存档」即可」）：
 * 「卡座与订台」页订台行的存档、取消存档、申请删除（最高权限「直接删除」）、批准与驳回，照 BarProductsPage 酒吧目录的写法；
 * 按权限码显示按钮，审批只认最高权限由服务端兜底。
 */
export function BarReservationLifecycleActions({ api, user, effectivePermissions, setActionResult, setGlobalError, row, onChanged }: Props) {
  // 同 BarProductsPage、StaffProfilesPage 判最高权限本人。
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const base = `/api/v1/bar/reservations/${row.id}`;

  /** 收理由：点「取消」返回 null，空白提示必填后返回 null。 */
  function askReason(message: string, emptyError: string): string | null {
    const reason = window.prompt(message);
    if (reason === null) return null;
    if (!reason.trim()) { setGlobalError(emptyError); return null; }
    return reason.trim();
  }

  // 第十八批 EI 段第 740 条 740-R2（BSM:1063「系统保留其到店记录」）：客人到店先登记，没点够最低消费开不了台的，台位再顺延保留。
  async function checkIn() {
    try {
      await api.post(`${base}/checkin`, {});
      setActionResult({ action: "bar_reservation_checked_in", id: row.id });
      await onChanged();
    } catch (e) {
      setGlobalError(e instanceof Error ? e.message : "登记到店失败");
    }
  }

  async function archive(on: boolean) {
    const reason = on ? askReason("存档理由：", "存档理由必填") : undefined;
    if (on && reason === null) return;
    try {
      await api.post(`${base}/${on ? "archive" : "unarchive"}`, reason ? { reason } : {});
      setActionResult({ action: on ? "bar_reservation_archived" : "bar_reservation_unarchived", id: row.id });
      await onChanged();
    } catch (e) {
      setGlobalError(e instanceof Error ? e.message : "存档操作失败");
    }
  }

  async function requestDelete() {
    const reason = askReason(isMaster ? "删除理由（最高权限本人发起即删除）：" : "删除理由（提交后需最高权限审批）：", "删除理由必填");
    if (reason === null) return;
    try {
      await api.post(`${base}/delete-request`, { reason });
      if (isMaster) setActionResult({ action: "bar_reservation_delete_approved", id: row.id, deleted: true });
      else setActionResult({ action: "bar_reservation_delete_requested", id: row.id });
      await onChanged();
    } catch (e) {
      setGlobalError(e instanceof Error ? e.message : "删除申请失败");
    }
  }

  async function decide(decision: "approved" | "rejected") {
    try {
      const decided = await api.post<{ deleted?: boolean }>(`${base}/delete-approve`, { decision });
      setActionResult({ action: decision === "approved" ? "bar_reservation_delete_approved" : "bar_reservation_delete_rejected",
        id: row.id, deleted: decided?.deleted ?? false });
      await onChanged();
    } catch (e) {
      setGlobalError(e instanceof Error ? e.message : "删除审批失败");
    }
  }

  const prefix = "bar-reservation";
  const actions: RowAction[] = row.deleteStatus === "pending"
    ? [
        { key: "approve", label: "批准删除", permissions: APPROVE, onClick: () => void decide("approved"), testId: `${prefix}-delete-approve-${row.id}` },
        { key: "reject", label: "驳回", permissions: APPROVE, danger: true, onClick: () => void decide("rejected"), testId: `${prefix}-delete-reject-${row.id}` },
      ]
    : row.archivedAt
    ? [
        { key: "unarchive", label: "取消存档", permissions: MANAGE, onClick: () => void archive(false), testId: `${prefix}-unarchive-${row.id}` },
        { key: "delete-request", label: isMaster ? "直接删除" : "申请删除", permissions: MANAGE, danger: true, onClick: () => void requestDelete(), testId: `${prefix}-delete-request-${row.id}` },
      ]
    : [
        ...(row.status === "reserved" && row.holdStatus === "held" && !row.arrivedAt
          ? [{ key: "checkin", label: "登记到店", permissions: MANAGE, onClick: () => void checkIn(), testId: `${prefix}-checkin-${row.id}` }]
          : []),
        { key: "archive", label: "存档", permissions: MANAGE, onClick: () => void archive(true), testId: `${prefix}-archive-${row.id}` },
      ];
  return <RowActions actions={actions} permissionsState={effectivePermissions} testId={`${prefix}-actions-${row.id}`} />;
}
