// 文件版本：V0.01
import React from "react";
import type { AdminApiClient, AdminPageProps } from "../../types";
import { PermissionButton } from "../../security/Can";
import { cnDate } from "../../components/RowDetailDrawer";
import { ApiError } from "../../../shared/apiError";

// 第十八批 DP 段第 512 条 512-R4（规矩 62「方案生效后改配置会让通票第一段超池：照追溯激励开审批——……会超池时可提申请，填理由、列出哪些票每份超多少，
// 有平台审批权限的人批了才生效……批准的超出额记下来，之后的改动不得再超过它；最高权限本人改的直接生效。」；规矩 19 相关的人看得到；规矩 40 写到人
// 「姓名（账号）」；规矩 48 送审没批的能撤回；2026-12-10 18DP 控制席判定第 1、4、6 点）：发起处（保存草案、提交改价的响应带超池明细）与被拦处
// （生效那一步 409 PASS_POOL_OVERFLOW）的「提交超池审批申请」，以及原行上这笔改动的超池审批状态。
export const POOL_OVERFLOW_BASE = "/api/v1/settlement/config/pool-overflow-applications";
const MASTER = "usr_master_authority";

/** 一张票在一个综合体超池的明细（同后端 OverflowLine，分）。 */
export type OverflowLine = {
  ticketName: string; projectName: string; firstSegmentCent: number; poolCent: number; excessCent: number; approvedExcessCent: number; fromDate: string;
};
/** 这次一张票在一个综合体的每份超出与已批超出，都取后端按「方案版本×票种×综合体」逐票比过的数：发起处取明细行，被拦处取 409 文案。 */
type TicketExcess = Pick<OverflowLine, "ticketName" | "projectName" | "excessCent" | "approvedExcessCent">;
/** 保存草案、提交改价的响应里与超池有关的键。 */
export type PoolOverflowSaved = { draftId?: string | null; pendingRuleVersionId?: string | null; poolOverflow?: OverflowLine[] | null };
/** 要申请的改动；tickets 是这次逐票的每份超出，more 是被拦文案「等 N 张」的 N（没写为 0），lines 只在发起处有。 */
export type PoolOverflowTarget = { changeType: string; changeId: string; tickets: TicketExcess[]; more: number; lines?: OverflowLine[] };
export type PoolOverflowApplication = {
  id: string; changeType: string; changeTypeLabel?: string | null; changeId: string; changeSummary?: string | null; initiatedBy: string;
  initiatedByName?: string | null; reason: string; status: string; maxExcessCent: number; submittedBy: string; submittedByName?: string | null;
  submittedAt?: string | null; decidedBy?: string | null; decidedByName?: string | null; decidedAt?: string | null; decisionNote?: string | null;
  lines?: Array<{ ticketName: string; projectName: string; fromDate: string; firstSegmentCent: number; poolCent: number; excessCent: number }>;
};

export const yuan = (cent: number) => `${(cent / 100).toLocaleString("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 })} 元`;
/** 规矩 40：写到人一律「姓名（账号）」，取不到姓名的只写账号。 */
export const person = (name: string | null | undefined, id: string | null | undefined) => (name ? `${name}（${id ?? ""}）` : id ?? "—");

/** 409 文案里逐票的「票名（综合体，第一段 X 元，池 Y 元，每份超出 Z 元，已批超出 W 元」（后端 PassPoolFloorGuard.overflowText 的写法；没有结构化附带数据的先例）。 */
const TICKET_TEXT = /[：；]([^：；]+?)（([^（，]+)，第一段 [\d,]+\.\d{2} 元，池 [\d,]+\.\d{2} 元，每份超出 ([\d,]+\.\d{2}) 元，已批超出 ([\d,]+\.\d{2}) 元/g;
const centOf = (text: string) => Math.round(Number(text.replace(/,/g, "")) * 100);

/** 被拦处：生效那一步 409 PASS_POOL_OVERFLOW 才给入口；逐票取文案里的票名、综合体、每份超出与已批超出（其余错误返回空）。 */
export function poolOverflowOf(error: unknown, changeType: string, changeId: string): PoolOverflowTarget | null {
  if (!(error instanceof ApiError) || error.detailCode !== "PASS_POOL_OVERFLOW") return null;
  const tickets = [...error.message.matchAll(TICKET_TEXT)].map((m) => ({ ticketName: m[1]!, projectName: m[2]!, excessCent: centOf(m[3]!),
    approvedExcessCent: centOf(m[4]!) }));
  return { changeType, changeId, tickets, more: Number(/；等 (\d+) 张/.exec(error.message)?.[1] ?? 0) };
}

/** 发起处：保存草案、提交改价照存照送审，响应带超池明细的当场给入口。 */
export function poolOverflowSaved(saved: PoolOverflowSaved | null | undefined, changeType: string): PoolOverflowTarget | null {
  const lines = saved?.poolOverflow ?? [];
  const changeId = saved?.draftId ?? saved?.pendingRuleVersionId;
  return lines.length && changeId ? { changeType, changeId, tickets: lines, more: 0, lines } : null;
}

/** 控制席判定第 6 点：逐票写明，按日期排、最多列 5 张，多的写「等 N 张」。 */
function overflowText(lines: OverflowLine[]): string {
  const sorted = [...lines].sort((a, b) => a.fromDate.localeCompare(b.fromDate));
  return `按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：${sorted.slice(0, 5).map((l) => `${l.ticketName}（${l.projectName}，第一段 `
    + `${yuan(l.firstSegmentCent)}，池 ${yuan(l.poolCent)}，每份超出 ${yuan(l.excessCent)}，已批超出 ${yuan(l.approvedExcessCent)}，自 ${cnDate(l.fromDate)}起）`).join("；")}`
    + `${lines.length > 5 ? `；等 ${lines.length} 张` : ""}。已照存，须先提交超池审批申请，批准后才能生效`;
}

/** 这笔改动最近一份超池审批申请（列表按提交时间倒序；没有为 null，读取中为 undefined）。 */
function useLatest(api: AdminApiClient, changeType: string, changeId: string, nonce: number) {
  const [latest, setLatest] = React.useState<PoolOverflowApplication | null | undefined>(undefined);
  React.useEffect(() => {
    let live = true;
    api.get<PoolOverflowApplication[]>(`${POOL_OVERFLOW_BASE}?change_type=${encodeURIComponent(changeType)}&change_id=${encodeURIComponent(changeId)}`)
      .then((rows) => {
        if (live) setLatest((Array.isArray(rows) ? rows : []).find((r) => r.changeType === changeType && r.changeId === changeId) ?? null);
      })
      .catch(() => { if (live) setLatest(null); });
    return () => { live = false; };
  }, [api, changeType, changeId, nonce]);
  return latest;
}

const ROW_STATUS: Record<string, string> = {
  pending: "超池待审批", approved: "超池审批已批准，待重新转正或批准", rejected: "超池审批已驳回", withdrawn: "超池审批已撤回",
};

/** 控制席判定第 4 点第二条：原行上写这笔改动的超池审批状态与提交人；没有申请的不写。nonce 是页面的刷新序号，申请块提交或撤回后随之重读。 */
export function PoolOverflowStatus({ api, changeType, changeId, nonce = 0 }: { api: AdminApiClient; changeType: string; changeId: string; nonce?: number }) {
  const latest = useLatest(api, changeType, changeId, nonce);
  if (!latest) return null;
  return <div className="admin-muted-action" data-testid={`pool-overflow-status-${changeId}`}>
    {ROW_STATUS[latest.status] ?? "超池审批"}（提交人 {person(latest.submittedByName, latest.submittedBy)}）</div>;
}

type Props = Pick<AdminPageProps, "api" | "effectivePermissions" | "user"> & {
  target: PoolOverflowTarget; permissions: string[]; blockedReason?: string; onChanged?: () => void;
};

/**
 * 控制席判定第 4 点第一条：待审写提交人、提交人本人或最高权限可撤回；已驳回、已撤回或没有的出提交框。已批准的：批准额按「方案版本×票种×综合体」逐票封顶
 * （后端 PassPoolTrialService.approvedCapCent），发起处明细与 409 列出的票都已超过各自的批准数（UnitPool.overflow），所以逐票写后端给的已批与本次超出、
 * 「须再申请」并出提交框，不在页面里拿已批申请重比（换了方案版本的行对不上，JDP2-18）；只有在这里刚提交、当即批准的（最高权限提交）写「请重新操作一次」。
 * 按钮与触发它的按钮同权限（缺权限由 PermissionButton 置灰）；blockedReason 是事先知道必被拒的原因（规矩 36）；onChanged 在提交或撤回成功后通知页面，
 * 原行的超池审批状态随之重读。
 */
export function PoolOverflowApply({ api, effectivePermissions, user, target, permissions, blockedReason, onChanged }: Props) {
  const [nonce, setNonce] = React.useState(0);
  const latest = useLatest(api, target.changeType, target.changeId, nonce);
  const [reason, setReason] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const [approvedFor, setApprovedFor] = React.useState<PoolOverflowTarget | null>(null);
  const isMaster = user.id === MASTER;

  async function run(work: () => Promise<unknown>) {
    setBusy(true);
    setError("");
    try { await work(); setReason(""); setNonce((n) => n + 1); onChanged?.(); } catch (e) { setError(e instanceof Error ? e.message : "操作失败"); } finally { setBusy(false); }
  }

  const reapply = latest?.status === "approved" && approvedFor !== target;
  const more = target.more || (target.tickets.length > 5 ? target.tickets.length : 0);
  const reapplyText = [...target.tickets.slice(0, 5).map((t) => `${t.ticketName}（${t.projectName}）已批超出 ${yuan(t.approvedExcessCent)}，本次每份超出 `
    + yuan(t.excessCent)), ...(more ? [`等 ${more} 张`] : [])].join("；") + "，须再申请";
  return (
    <div className="admin-preview" data-testid="pool-overflow-apply">
      {target.lines ? <p data-testid="pool-overflow-saved">{overflowText(target.lines)}</p> : null}
      {latest === undefined ? null : latest?.status === "pending" ? (
        <p data-testid="pool-overflow-pending">已提交超池审批申请，待平台审批（提交人 {person(latest.submittedByName, latest.submittedBy)}）
          {latest.submittedBy === user.id || isMaster ? <button type="button" data-testid="pool-overflow-withdraw" disabled={busy}
            onClick={() => void run(() => api.post(`${POOL_OVERFLOW_BASE}/${encodeURIComponent(latest.id)}/withdraw`, {}))}>撤回</button> : null}</p>
      ) : latest?.status === "approved" && !reapply ? (
        <p data-testid="pool-overflow-approved">超池审批已批准，请重新操作一次</p>
      ) : (
        <div className="admin-form-row">
          {reapply ? <span data-testid="pool-overflow-reapply">{reapplyText}</span> : null}
          <label>超池审批申请理由<input data-testid="pool-overflow-apply-reason" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={permissions} data-testid="pool-overflow-apply-submit"
            disabled={busy || !reason.trim() || Boolean(blockedReason)} disabledHint={blockedReason ?? "请先填写理由"}
            onClick={() => void run(async () => {
              const landed = await api.post<PoolOverflowApplication>(POOL_OVERFLOW_BASE, { changeType: target.changeType, changeId: target.changeId,
                reason: reason.trim() });
              if (landed?.status === "approved") setApprovedFor(target);
            })}>
            提交超池审批申请</PermissionButton>
          {blockedReason ? <span data-testid="pool-overflow-apply-blocked">{blockedReason}</span> : null}
        </div>
      )}
      {error ? <p className="admin-error" data-testid="pool-overflow-apply-error">{error}</p> : null}
    </div>
  );
}
