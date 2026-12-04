// 文件版本：V0.01
import React from "react";
import type { AdminPageProps } from "../../types";
import { useCan } from "../../security/Can";
import { cnDate } from "../../components/RowDetailDrawer";
import { retroImpact, retroYuan } from "../../i18n/retroLabels";
import { RETRO_BASE, RetroSummaryView, readRetro, retroEvidenceLinks, writeRetro, type RetroApplication, type RetroItem } from "./RetroApplicationSummary";
import { RetroApplicationForm, type RetroIncentivePrefill, type RetroVersion } from "./RetroApplicationForm";
import { RetroServiceFeeTickets } from "./RetroServiceFeeTickets";

// 第十八批 DH 段第 395 条 E1-R17、E1-R21（追-8 时间线；追-94 对方结清；2026-12-02 RF-Q1/E1C-Q1「对方已按此费率结过」0 元登记、E1-Q1 按登记数等比例分、
// E1-Q2「不执行了」只有最高权限、E1-Q3 多登的留在收款公司）：申请详情——摘要、时间线、对方结清与登记表、撤回／改后再交／执行／不执行了；
// 按钮按权限与状态显隐（settlement.config.manage、finance.ar_ap.manage；最高权限专属按钮看 isMaster）。
const MANAGE = ["settlement.config.manage"];
const AR_AP = ["finance.ar_ap.manage"];
const EMPTY_REG = { refunded: "", paid: "", settledOn: "", alreadyAtRate: false };

type Props = Pick<AdminPageProps, "api" | "effectivePermissions"> & {
  id: string; versions: RetroVersion[]; isMaster: boolean; userId: string; submitHints?: string[] | null;
  onChanged: () => void; onIncentive: (prefill: RetroIncentivePrefill) => void;
};

export function RetroApplicationDetail({ api, effectivePermissions, id, versions, isMaster, userId, submitHints, onChanged, onIncentive }: Props) {
  const [app, setApp] = React.useState<RetroApplication | null>(null);
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [resubmitting, setResubmitting] = React.useState(false);
  const [tickets, setTickets] = React.useState<RetroItem | null>(null);
  const [reg, setReg] = React.useState(EMPTY_REG);
  const [regFiles, setRegFiles] = React.useState<{ id: string; name: string }[]>([]);
  // 追-20「提交提示、批准拦」、E1-R3、E1-R21 二：提示只在写请求（提交、改后再交、登记、执行等）的响应里，GET 详情恒为空，单独存最近一次写的。
  const [hints, setHints] = React.useState<string[]>(submitHints ?? []);
  const [page, setPage] = React.useState(1);
  const canManage = useCan(effectivePermissions, MANAGE);
  const canArAp = useCan(effectivePermissions, AR_AP);

  const load = React.useCallback(async () => {
    try { setApp(await readRetro(api, id, page)); }
    catch (e) { setError(e instanceof Error ? e.message : "追溯申请读取失败"); }
  }, [api, id, page]);
  React.useEffect(() => { void load(); }, [load]);

  async function run(work: () => Promise<RetroApplication>) {
    setBusy(true);
    setError("");
    try { setHints((await work())?.hints ?? []); await load(); onChanged(); } catch (e) { setError(e instanceof Error ? e.message : "操作失败"); } finally { setBusy(false); }
  }
  const act = (path: string) => run(() => writeRetro(api, `${RETRO_BASE}/${encodeURIComponent(id)}/${path}`, {}));

  async function upload(files: FileList | null) {
    try {
      for (const file of Array.from(files ?? [])) {
        if (!api.postForm) throw new Error("当前环境不能上传附件");
        const form = new FormData();
        form.append("file", file);
        form.append("business_type", "settlement_config_retro_application");
        const saved = await api.postForm<{ id: string }>("/api/v1/evidence/attachments/upload", form);
        setRegFiles((cur) => [...cur, { id: saved.id, name: file.name }]);
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : "凭证上传失败");
    }
  }

  function register() {
    const refundedCent = reg.alreadyAtRate ? 0 : Math.round(Number(reg.refunded || "0") * 100);
    const paidCent = reg.alreadyAtRate ? 0 : Math.round(Number(reg.paid || "0") * 100);
    if (!reg.settledOn) { setError("结清日期必填。"); return; }
    if (regFiles.length === 0) { setError("请上传对账单等凭证（至少一份）。"); return; }
    if (!reg.alreadyAtRate && refundedCent <= 0 && paidCent <= 0) { setError("对方退回与我们补付至少填一项，或勾选「对方已按此费率结过」。"); return; }
    void run(async () => {
      const saved = await writeRetro(api, `${RETRO_BASE}/${encodeURIComponent(id)}/counterparty-settlements`, {
        alreadyAtRate: reg.alreadyAtRate, refundedCent, paidCent, settledOn: reg.settledOn, evidenceAttachmentIds: regFiles.map((f) => f.id),
      });
      setReg(EMPTY_REG);
      setRegFiles([]);
      return saved;
    });
  }

  if (!app) return error ? <p className="admin-error">{error}</p> : <p className="admin-muted-action">追溯申请读取中…</p>;
  const mine = app.submittedBy === userId;
  const cp = app.counterparty;
  const open = !app.remainderClosedAt;
  const waitingMore = app.status === "executed" && open && (cp?.directions ?? []).some((d) => d.remainingCent > 0);
  // 已分＝min(登记, 系统数)（2026-12-02 E1-Q3「最多按系统算的分」）：登记多于系统数而已分足的不算还没分。
  const unallocated = app.status === "executed" && open && (cp?.directions ?? []).some((d) => Math.min(d.registeredCent, d.systemCent) > d.allocatedCent);
  const returnNote = [...(app.events ?? [])].reverse().find((e) => e.event === "returned")?.note;
  const capped = (item: RetroItem) => `${item.originalLabel ?? ""}${app.versionLabel}`.includes("封顶");

  return (
    <div data-testid={`retro-detail-${app.id}`}>
      <RetroSummaryView app={{ ...app, hints }} onTickets={setTickets} onPage={setPage} />
      {tickets ? <RetroServiceFeeTickets api={api} applicationId={app.id} monthId={tickets.documentId} title={tickets.documentLabel}
        capped={capped(tickets)} onClose={() => setTickets(null)} /> : null}
      {app.status === "returned" ? <p className="admin-error" data-testid="retro-return-note">退回理由：{returnNote ?? "（未写）"}</p> : null}
      {app.events?.length ? (
        <ol data-testid="retro-events">{app.events.map((e, i) => (
          <li key={i}>{cnDate(e.createdAt)} {e.actorName ?? "—"} {e.eventLabel}{e.note ? `：${e.note}` : ""}
            {e.impactCent != null ? `（${e.itemCount ?? 0} 笔，${retroImpact(e.impactCent)}）` : ""}</li>
        ))}</ol>
      ) : null}
      {app.incentives?.length ? <p>已批追溯激励：{app.incentives.map((x) => `${x.ticketCount} 张，多贴 ${retroYuan(x.subsidyCent)}（${x.decidedByName ?? "—"}批准）`).join("；")}</p> : null}
      {cp ? (
        <div data-testid="retro-counterparty">
          <h5>对方结清</h5>
          <table className="admin-table">
            <thead><tr><th>方向</th><th>系统应结</th><th>已登记</th><th>已分</th><th>还差</th><th>说明</th></tr></thead>
            <tbody>{cp.directions.map((d) => (
              <tr key={d.direction}><td>{d.directionLabel}</td><td>{retroYuan(d.systemCent)}</td><td>{retroYuan(d.registeredCent)}</td>
                <td>{retroYuan(d.allocatedCent)}</td><td>{retroYuan(d.remainingCent)}</td><td>{d.text}</td></tr>
            ))}</tbody>
          </table>
          <ul>{cp.settlements.map((s) => (
            <li key={s.id}>{cnDate(s.settledOn)} {s.registeredByName ?? "—"} 登记：{s.alreadyAtRate ? "对方已按此费率结过（0 元）" : `对方退回 ${retroYuan(s.refundedCent)}、我们补付 ${retroYuan(s.paidCent)}`}
              {retroEvidenceLinks(s.evidenceAttachmentIds, "凭证")}</li>
          ))}</ul>
          {/* E1-R21 一：pending_review、pending_execute、approved、executed（还差的没关）可登，与后端 registerCounterparty 同口径。 */}
          {canArAp && (["pending_review", "pending_execute", "approved"].includes(app.status) || (app.status === "executed" && open)) ? (
            <div className="admin-form-row" data-testid="retro-counterparty-form">
              <label><input type="checkbox" data-testid="retro-cp-at-rate" checked={reg.alreadyAtRate}
                onChange={(e) => setReg({ ...reg, alreadyAtRate: e.target.checked, refunded: "", paid: "" })} />对方已按此费率结过</label>
              <label>对方退回（元）<input data-testid="retro-cp-refunded" type="number" min={0} step="0.01" disabled={reg.alreadyAtRate}
                value={reg.alreadyAtRate ? "0" : reg.refunded} onChange={(e) => setReg({ ...reg, refunded: e.target.value })} /></label>
              <label>我们补付（元）<input data-testid="retro-cp-paid" type="number" min={0} step="0.01" disabled={reg.alreadyAtRate}
                value={reg.alreadyAtRate ? "0" : reg.paid} onChange={(e) => setReg({ ...reg, paid: e.target.value })} /></label>
              <label>结清日期<input data-testid="retro-cp-date" type="date" value={reg.settledOn} onChange={(e) => setReg({ ...reg, settledOn: e.target.value })} /></label>
              <label>对账单等凭证<input data-testid="retro-cp-evidence" type="file" multiple onChange={(e) => { void upload(e.target.files); e.target.value = ""; }} /></label>
              <ul>{regFiles.map((f) => <li key={f.id}>{f.name}</li>)}</ul>
              <button type="button" data-testid="retro-cp-submit" disabled={busy} onClick={register}>登记对方结清</button>
            </div>
          ) : null}
        </div>
      ) : null}
      <div className="admin-form-row">
        {canManage && (mine || isMaster) && ["pending_review", "pending_execute", "returned"].includes(app.status)
          ? <button type="button" data-testid="retro-withdraw" disabled={busy} onClick={() => void act("withdraw")}>撤回</button> : null}
        {canManage && (mine || isMaster) && app.status === "returned"
          ? <button type="button" data-testid="retro-resubmit" disabled={busy} onClick={() => setResubmitting(true)}>改后再交</button> : null}
        {canManage && ((app.status === "pending_execute" && isMaster) || (app.status === "approved" && (cp?.settlements.length ?? 0) > 0) || unallocated)
          ? <button type="button" data-testid="retro-execute" disabled={busy} onClick={() => void act("execute")}>执行</button> : null}
        {canManage && isMaster && (app.status === "approved" || waitingMore)
          ? <button type="button" data-testid="retro-abandon" disabled={busy} onClick={() => void act("abandon")}>不执行了</button> : null}
      </div>
      {resubmitting ? <RetroApplicationForm api={api} effectivePermissions={effectivePermissions} versions={versions} isMaster={isMaster} resubmit={app}
        onIncentive={onIncentive} onDone={(saved) => { setResubmitting(false); setHints(saved.hints ?? []); void load(); onChanged(); }} /> : null}
      {error ? <p className="admin-error" data-testid="retro-detail-error">{error}</p> : null}
    </div>
  );
}
