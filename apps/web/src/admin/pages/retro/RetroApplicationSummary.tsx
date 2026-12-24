// 文件版本：V0.02
import React from "react";
import type { AdminPageProps } from "../../types";
import { cnDate } from "../../components/RowDetailDrawer";
import { TablePager } from "../../components/TablePager";
import { withBase } from "../../../basePath";
import {
  RETRO_BUCKET_LABELS, RETRO_DOCUMENT_TYPE_LABELS, RETRO_FEE_NAMES, RETRO_MONEY_KIND_LABELS, RETRO_REASON_LABELS, RETRO_SPLIT_BILL_DOCUMENT_TYPES,
  RETRO_STATUS_LABELS, retroImpact, retroYuan,
} from "../../i18n/retroLabels";

// 第十八批 DH 段第 395 条 E1-R6、E1-R17（BSM:521「……追溯的范围与影响金额逐笔留痕。」；追-1、追-5、追-15、追-22、追-36、追-45、追-97、追-155；
// 已-13 两个数并存）：追溯申请的只读摘要——申请页详情与审批页（审批链、主管复核）共用；全中文、不露内部编号。
export const RETRO_BASE = "/api/v1/settlement/config/retro-applications";

// 详情与提交、改后再交的响应带逐笔 items 数组：用 getData／postData 取整份（get／post 会把带 items 的 data 拍平成逐笔数组）。
// 逐笔分页（E1-R6「items：分页（page、size，默认 50）」）：第 1 页不带参数，后端缺省第 1 页、每页 50 笔。
export function readRetro(api: AdminPageProps["api"], id: string, page = 1): Promise<RetroApplication> {
  const path = `${RETRO_BASE}/${encodeURIComponent(id)}${page > 1 ? `?page=${page}` : ""}`;
  return api.getData ? api.getData<RetroApplication>(path) : api.get<RetroApplication>(path);
}
export function writeRetro(api: AdminPageProps["api"], path: string, body: Record<string, unknown>): Promise<RetroApplication> {
  return api.postData ? api.postData<RetroApplication>(path, body) : api.post<RetroApplication>(path, body);
}

export type RetroItem = {
  documentType: string; documentId: string; documentLabel: string; businessDate: string; originalLabel?: string | null;
  originalAmountCent: number; retroAmountCent: number; impactCent: number; originalFeeCent?: number | null; retroFeeCent?: number | null;
  selfOnly: boolean; destination?: string | null; reversedNote?: string | null;
};
type Summary = { itemCount: number; impactCent: number; unaffectedCount: number; payCent: number; collectCent: number };
type Party = { bucket: string; partyType: string; partyId: string; partyName?: string | null; moneyKind: string; payCent: number; collectCent: number; hasOpenDispute: boolean };
type Direction = { direction: string; directionLabel: string; systemCent: number; registeredCent: number; allocatedCent: number; remainingCent: number; overCent: number; closed: boolean; text: string };
export type RetroApplication = {
  id: string; configType: string; configId: string; feeLabel: string; versionLabel: string; versionReplaced: boolean;
  retroFrom: string; retroTo: string; rangeText?: string | null; allProjects: boolean; projectIds: string[]; projectNames?: string | null;
  reasonCategory: string; reason: string; evidenceAttachmentIds: string[]; status: string; submittedBy: string; submittedByName?: string | null;
  submittedImpactCent: number; submittedItemCount: number; executedImpactCent?: number | null; executedItemCount?: number | null;
  netImpactCent?: number | null; submittedAt: string; executedAt?: string | null; remainderClosedAt?: string | null;
  events?: { event: string; eventLabel: string; actorName?: string | null; note?: string | null; impactCent?: number | null; itemCount?: number | null; createdAt: string }[] | null;
  submittedSummary?: Summary | null; executedSummary?: Summary | null;
  changes?: { documentLabel: string; change: string; text: string }[] | null;
  byOriginal?: { originalLabel: string; itemCount: number; payCent: number; collectCent: number }[] | null;
  parties?: Party[] | null;
  months?: { month: string; monthLabel: string; closed: boolean; dividend: boolean; crossYear: boolean }[] | null;
  items?: RetroItem[] | null; itemsTotal?: number | null; page?: number | null; size?: number | null; unaffectedNote?: string | null;
  counterparty?: { directions: Direction[]; settlements: { id: string; alreadyAtRate: boolean; refundedCent: number; paidCent: number; settledOn: string;
    evidenceAttachmentIds?: string[] | null; registeredByName?: string | null }[] } | null;
  notes?: string[] | null; hints?: string[] | null;
  dailyCloses?: { dailyCloseId?: string | null; scopeName?: string | null; businessDate: string; docCount: number; payCent: number; collectCent: number; text: string }[] | null;
  incentives?: { id: string; ticketCount: number; subsidyCent: number; decidedByName?: string | null }[] | null;
};

const fen = (cent?: number | null) => ((cent ?? 0) / 100).toFixed(2);
/** 凭证链接（E1-R17 详情「凭证」；同 ApprovalChainPage 的写法）。 */
export const retroEvidenceLinks = (ids: string[] | null | undefined, label: string) => (ids ?? []).map((id, i) => (
  <a key={id} href={withBase(`/api/v1/evidence/attachments/${encodeURIComponent(id)}/file`)} target="_blank" rel="noreferrer"> {label} {i + 1}</a>
));
const summaryText = (s?: Summary | null) => (s ? `${s.itemCount} 笔，${retroImpact(s.impactCent)}（补 ${retroYuan(s.payCent)}、退 ${retroYuan(s.collectCent)}）` : "—");

/** onPage 只有申请页详情传（逐笔翻页）；审批页不传，只列第一页（E1-R6 审批页「不显示全部逐笔」）。 */
export function RetroSummaryView({ app, onTickets, onPage }: { app: RetroApplication; onTickets?: (item: RetroItem) => void; onPage?: (page: number) => void }) {
  const parties = app.parties ?? [];
  const items = app.items ?? [];
  return (
    <div data-testid={`retro-summary-${app.id}`}>
      <h4>{app.feeLabel} · {RETRO_STATUS_LABELS[app.status] ?? "其他状态"}</h4>
      <p>版本：{app.versionLabel}{app.versionReplaced ? <strong data-testid="retro-version-replaced">（该版已被替换，仍按申请时的版本执行）</strong> : null}</p>
      <p>追溯范围：{app.rangeText || `${cnDate(app.retroFrom)} 至 ${cnDate(app.retroTo)}`}；综合体：{app.projectNames || "—"}</p>
      <p>原因：{RETRO_REASON_LABELS[app.reasonCategory] ?? "其他"}；理由：{app.reason}；提交人：{app.submittedByName ?? "—"}（{cnDate(app.submittedAt)}）
        {retroEvidenceLinks(app.evidenceAttachmentIds, "查看凭证")}</p>
      <p data-testid="retro-numbers">提交时：{summaryText(app.submittedSummary)}；执行时：{summaryText(app.executedSummary)}
        {app.changes?.length ? `；${app.changes.length} 笔变动` : ""}{app.netImpactCent != null ? `；冲回后净额 ${retroImpact(app.netImpactCent)}` : ""}</p>
      {app.changes?.length ? <ul data-testid="retro-changes">{app.changes.map((c, i) => <li key={i}>{c.documentLabel}：{c.text}</li>)}</ul> : null}
      {app.byOriginal?.length ? (
        <table className="admin-table" data-testid="retro-by-original">
          <thead><tr><th>原来按</th><th>笔数</th><th>少补</th><th>多退</th></tr></thead>
          <tbody>{app.byOriginal.map((g) => <tr key={g.originalLabel}><td>{g.originalLabel}</td><td>{g.itemCount}</td><td>{retroYuan(g.payCent)}</td><td>{retroYuan(g.collectCent)}</td></tr>)}</tbody>
        </table>
      ) : null}
      {Object.entries(RETRO_BUCKET_LABELS).map(([bucket, title]) => {
        const rows = parties.filter((p) => p.bucket === bucket);
        return rows.length ? (
          <div key={bucket} data-testid={`retro-parties-${bucket}`}>
            <h5>{title}</h5>
            <table className="admin-table">
              <thead><tr><th>对方</th><th>款项</th><th>补</th><th>退</th></tr></thead>
              <tbody>{rows.map((p, i) => (
                <tr key={i}>
                  <td>{p.partyName ?? "—"}{p.hasOpenDispute ? <span className="admin-error">（有未结异议）</span> : null}</td>
                  <td>{bucket === "pending" && p.moneyKind === "voucher" ? "还没核销的券" : RETRO_MONEY_KIND_LABELS[p.moneyKind] ?? "其他款项"}</td>
                  <td>{retroYuan(p.payCent)}</td><td>{retroYuan(p.collectCent)}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        ) : null;
      })}
      {app.months?.length ? (
        <p data-testid="retro-months">所涉月份：{app.months.map((m) => `${m.monthLabel}${[m.closed ? "已封账" : "", m.dividend ? "已分红" : "", m.crossYear ? "跨年" : ""].filter(Boolean).map((t) => `（${t}）`).join("")}`).join("、")}</p>
      ) : null}
      <table className="admin-table" data-testid="retro-items">
        <thead><tr><th>单据</th><th>日期</th><th>原来按</th><th>原→新</th><th>影响</th><th>去向</th></tr></thead>
        <tbody>{items.length === 0 ? <tr><td colSpan={6}>无影响金额</td></tr> : items.map((i) => (
          <tr key={`${i.documentType}|${i.documentId}`} data-testid={`retro-item-${app.id}-${i.documentId}`}>
            <td>{RETRO_DOCUMENT_TYPE_LABELS[i.documentType] ?? "其他单据"} {i.documentLabel}
              {i.documentType === "single_bar_service_fee_month" && onTickets
                ? <button type="button" data-testid={`retro-tickets-open-${i.documentId}`} onClick={() => onTickets(i)}>看每张票</button> : null}</td>
            <td>{i.documentType === "points_voucher" ? "发券营业日" : "营业日"} {cnDate(i.businessDate)}</td>
            <td>{i.originalLabel ?? "—"}</td>
            <td>{i.originalFeeCent != null && i.retroFeeCent != null
              ? `${RETRO_FEE_NAMES[i.documentType] ?? "费用"} ${fen(i.originalFeeCent)}→${fen(i.retroFeeCent)}`
              : `${fen(i.originalAmountCent)}→${fen(i.retroAmountCent)}`}</td>
            <td>{retroImpact(i.impactCent)}{i.selfOnly ? "（自收，不产生补退）" : ""}{i.reversedNote ? `；${i.reversedNote}` : ""}</td>
            <td>{i.destination ?? "—"}</td>
          </tr>
        ))}</tbody>
      </table>
      {onPage ? (
        <TablePager testid="retro-items-pager" page={app.page ?? 1} pageCount={Math.max(1, Math.ceil((app.itemsTotal ?? 0) / (app.size || 50)))}
          total={app.itemsTotal ?? 0} onPrev={() => onPage((app.page ?? 1) - 1)} onNext={() => onPage((app.page ?? 1) + 1)} />
      ) : (app.itemsTotal ?? 0) > items.length ? <p className="admin-muted-action">共 {app.itemsTotal} 笔，此处列前 {items.length} 笔。</p> : null}
      {items.some((i) => RETRO_SPLIT_BILL_DOCUMENT_TYPES.has(i.documentType))
        ? <p className="admin-muted-action" data-testid="retro-split-bill-note">各家补退以分账单为准，可能与逐笔合计差几分。</p> : null}
      {app.unaffectedNote ? <p className="admin-muted-action">{app.unaffectedNote}</p> : null}
      {(app.notes ?? []).map((n, i) => <p key={`n${i}`} className="admin-muted-action">{n}</p>)}
      {(app.hints ?? []).map((h, i) => <p key={`h${i}`} className="admin-error">{h}</p>)}
      {app.dailyCloses?.length ? (
        <table className="admin-table" data-testid="retro-daily-closes">
          <thead><tr><th>受影响的日结</th><th>营业日</th><th>笔数</th><th>少补</th><th>多退</th></tr></thead>
          <tbody>{app.dailyCloses.map((d, i) => (
            <tr key={i}><td>{d.scopeName ?? "—"}{d.dailyCloseId ? "" : "（该日未做日结）"}</td><td>{cnDate(d.businessDate)}</td><td>{d.docCount}</td>
              <td>{retroYuan(d.payCent)}</td><td>{retroYuan(d.collectCent)}</td></tr>
          ))}</tbody>
        </table>
      ) : null}
    </div>
  );
}

/** 审批页用：按编号读详情再显示摘要。 */
export function RetroApplicationSummary({ api, id }: { api: AdminPageProps["api"]; id: string }) {
  const [app, setApp] = React.useState<RetroApplication | null>(null);
  const [error, setError] = React.useState("");
  React.useEffect(() => {
    let alive = true;
    readRetro(api, id)
      .then((data) => { if (alive) setApp(data); })
      .catch((e: unknown) => { if (alive) setError(e instanceof Error ? e.message : "追溯申请读取失败"); });
    return () => { alive = false; };
  }, [api, id]);
  if (error) return <p className="admin-error">{error}</p>;
  return app ? <RetroSummaryView app={app} /> : <p className="admin-muted-action">追溯申请读取中…</p>;
}
