// 文件版本：V0.01
// 第 794 条（BSM:1197「实物废弃环节两种情形均须留存现场视频与照片，并经该酒吧对应的财务业务伙伴确认后方可废弃」）、
// 第 572 条（BSM:575「纠错走冲正而不是删除」）：报损单清单——补传现场照片视频、财务确认可以废弃、主管更正。
// 库存台账页与高价值复核页挂同一个组件；能不能办、为什么不能办都取接口给的，页面不另判。
import React from "react";
import { withBase } from "../../basePath";
import { AdminDataState } from "../components/AdminDataState";
import { FormModal } from "../components/FormModal";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { cnDate } from "../components/RowDetailDrawer";
import { TablePager } from "../components/TablePager";
import { useServerPagedRows } from "../hooks/useServerPagedRows";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { useCan } from "../security/Can";
import { DamageAmountFields, damageAmountBody, damageAmountError, damageLocationLabel, damageText, type DamageAmount } from "./InventoryDamageReportModal";
import { StoredWineEvidenceUpload, type StoredWineEvidenceFile } from "./StoredWineEvidenceUpload";
import type { AdminApiClient, AdminPageProps, InventoryItemRow, StockBalanceRow } from "../types";

const BASE = "/api/v1/inventory/damage-reports";
const STATUS = KEY_VALUE_LABELS.disposal_status ?? {};

type DamageReport = {
  id: string; itemId: string; itemName: string; locationId: string; quantity: number; unit?: string | null; volumeMl?: number | null; reason?: string | null;
  disposalStatus: string; photoAttachmentIds: string[]; videoAttachmentIds: string[]; createdAt: string; createdByLabel?: string | null;
  reviewedByLabel?: string | null; confirmedByLabel?: string | null; confirmedAt?: string | null;
  correctedByLabel?: string | null; correctedAt?: string | null; correctionReason?: string | null; correctsAdjustmentId?: string | null; correctedToId?: string | null;
  canAddEvidence: boolean; addEvidenceBlockedReason?: string | null; canConfirm: boolean; confirmBlockedReason?: string | null;
  canCorrect: boolean; correctBlockedReason?: string | null; canReplace: boolean;
};
type Correction = { items: InventoryItemRow[]; balances: StockBalanceRow[]; onDone: () => Promise<void> };
type Props = Pick<AdminPageProps, "api" | "effectivePermissions" | "setActionResult"> & {
  /** 打开时先筛哪一步；不给就列全部。 */
  initialStatus?: string;
  /** 更正要选物料与库位，只有库存台账页给。 */
  correction?: Correction;
};
type FormProps = { row: DamageReport; submitting: boolean; error: string; onClose: () => void; onSubmit: (body: Record<string, unknown>) => void };

export function evidenceLinks(ids: string[] | undefined, label: string) {
  return (ids ?? []).map((id, index) => (
    <a key={id} href={withBase(`/api/v1/evidence/attachments/${encodeURIComponent(id)}/file`)} target="_blank" rel="noreferrer">
      {label}{index + 1}{" "}
    </a>
  ));
}

export function InventoryDamageReportPanel({ api, effectivePermissions, setActionResult, initialStatus = "all", correction }: Props) {
  // 进度筛选借用分页的关键词位：换筛选即回第一页重读。
  const reports = useServerPagedRows<DamageReport>((page, size, keyword) => {
    const status = keyword || initialStatus;
    return api.getPaged(`${BASE}?page=${page}&page_size=${size}${status === "all" ? "" : `&disposal_status=${status}`}`);
  }, 20, { fallbackMessage: "报损单读取失败" });
  const canReadEvidence = useCan(effectivePermissions, ["evidence.timeline.view"]);
  const [form, setForm] = React.useState<{ kind: "evidence" | "correct"; row: DamageReport } | null>(null);
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const [notice, setNotice] = React.useState("");

  function open(kind: "evidence" | "correct", row: DamageReport) {
    setError("");
    setNotice("");
    setForm({ kind, row });
  }

  async function write<T>(row: DamageReport, path: string, action: "inventory_damage_evidence_added" | "inventory_damage_disposal_confirmed" | "inventory_damage_corrected",
    body: Record<string, unknown>, done: (result: T) => string) {
    const requestBody = { idempotency_key: `${action}-${row.id}-${Date.now()}`, ...body };
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const result = await api.post<T>(`${BASE}/${encodeURIComponent(row.id)}/${path}`, requestBody);
      setActionResult({ action, requestBody, result });
      setForm(null);
      setNotice(done(result));
      reports.reload();
      if (path === "corrections") await correction?.onDone();
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "办理失败");
    } finally {
      setBusy(false);
    }
  }

  function evidence(row: DamageReport) {
    const photos = row.photoAttachmentIds.length;
    const videos = row.videoAttachmentIds.length;
    if (photos + videos === 0) return "还没有";
    if (!canReadEvidence) return `照片 ${photos} 个、视频 ${videos} 个（没有查看凭证的权限）`;
    return <>{evidenceLinks(row.photoAttachmentIds, "照片")}{evidenceLinks(row.videoAttachmentIds, "视频")}</>;
  }

  function progress(row: DamageReport) {
    return (
      <>
        <div>{STATUS[row.disposalStatus]}</div>
        {row.correctsAdjustmentId ? <div>更正后另登的单</div> : null}
        {row.reviewedByLabel ? <div>主管复核：{row.reviewedByLabel}</div> : null}
        {row.confirmedAt ? <div>财务确认：{row.confirmedByLabel} · {cnDate(row.confirmedAt)}</div> : null}
        {row.correctedAt ? <div>更正：{row.correctedByLabel} · {cnDate(row.correctedAt)} · {row.correctionReason}</div> : null}
        {!row.correctedToId ? null : reports.rows.some((other) => other.id === row.correctedToId)
          ? <button type="button" onClick={() => document.getElementById(`damage-report-${row.correctedToId}`)?.scrollIntoView({ block: "center" })}>查看更正后的报损单</button>
          : <div>更正后的报损单在全部报损单里，登记时间与更正时间相同</div>}
      </>
    );
  }

  return (
    <section className="admin-panel" data-testid="damage-report-panel">
      <h3>报损单</h3>
      <p className="admin-muted-action">扣了库存不等于可以废弃：现场照片和视频补齐并经财务确认后，实物才能废弃。</p>
      <label>处理进度<select data-testid="damage-report-filter" value={reports.keyword || initialStatus} onChange={(event) => reports.search(event.target.value)}>
        <option value="all">全部</option>
        {Object.entries(STATUS).map(([value, text]) => <option key={value} value={value}>{text}</option>)}
      </select></label>
      {notice ? <p role="status" data-testid="damage-report-notice">{notice}</p> : null}
      {error && !form ? <div role="alert" className="admin-inline-error" data-testid="damage-report-error">{error}</div> : null}
      <AdminDataState loading={reports.loading} error={reports.error} empty={reports.total === 0} onRetry={reports.reload}>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="damage-report-table">
            <thead><tr><th>登记人与时间</th><th>物品与数量</th>{correction ? <th>库位</th> : null}<th>情形与说明</th><th>照片／视频</th><th>处理进度</th><th>操作</th></tr></thead>
            <tbody>
              {reports.rows.map((row) => (
                <tr key={row.id} id={`damage-report-${row.id}`} data-testid={`damage-report-row-${row.id}`}>
                  <td>{row.createdByLabel ?? "—"} · {cnDate(row.createdAt)}</td>
                  <td>{damageText(row.itemName, row)}</td>
                  {correction ? <td>{damageLocationLabel(correction.balances, row.locationId)}</td> : null}
                  <td>{row.reason ?? "—"}</td>
                  <td>{evidence(row)}</td>
                  <td>{progress(row)}</td>
                  <td>
                    <button type="button" data-testid={`damage-report-evidence-${row.id}`} disabled={busy || !row.canAddEvidence}
                      title={row.addEvidenceBlockedReason ?? undefined} onClick={() => open("evidence", row)}>补传照片视频</button>{" "}
                    <HighRiskConfirm label="确认可以废弃" impact="确认后这件报损物品可以废弃。" data-testid={`damage-report-confirm-${row.id}`}
                      disabled={busy || !row.canConfirm} disabledHint={row.confirmBlockedReason ?? undefined}
                      onConfirm={() => void write(row, "disposal-confirmation", "inventory_damage_disposal_confirmed", {}, () => "已确认，这件报损物品可以废弃。")} />{" "}
                    {correction ? <button type="button" data-testid={`damage-report-correct-${row.id}`} disabled={busy || !row.canCorrect}
                      title={row.correctBlockedReason ?? undefined} onClick={() => open("correct", row)}>更正</button> : null}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <TablePager testid="damage-report-pager" page={reports.page} pageCount={reports.pageCount} total={reports.total} onPrev={reports.prev} onNext={reports.next} />
        </div>
      </AdminDataState>
      {form?.kind === "evidence" ? (
        <EvidenceForm api={api} row={form.row} submitting={busy} error={error} onClose={() => setForm(null)}
          onSubmit={(body) => void write(form.row, "disposal-evidence", "inventory_damage_evidence_added", body, () => "已补传；照片和视频都齐了就等财务确认。")} />
      ) : null}
      {form?.kind === "correct" && correction ? (
        <CorrectionForm row={form.row} items={correction.items} balances={correction.balances} submitting={busy} error={error} onClose={() => setForm(null)}
          onSubmit={(body) => void write<{ replacement?: { status: string } | null }>(form.row, "corrections", "inventory_damage_corrected", body, ({ replacement }) =>
            `已冲回原登记，库存已恢复${!replacement ? "" : replacement.status === "completed" ? "；更正后的报损已扣减" : "；更正后的报损已提交，等主管复核后再扣减"}。`)} />
      ) : null}
    </section>
  );
}

function EvidenceForm({ api, row, submitting, error, onClose, onSubmit }: FormProps & { api: AdminApiClient }) {
  const [photos, setPhotos] = React.useState<StoredWineEvidenceFile[]>([]);
  const [videos, setVideos] = React.useState<StoredWineEvidenceFile[]>([]);
  const [photoUploading, setPhotoUploading] = React.useState(false);
  const [videoUploading, setVideoUploading] = React.useState(false);
  return (
    <FormModal open title="补传现场照片视频" description={`${damageText(row.itemName, row)}。只追加，不覆盖已有的。`} testId="damage-report-evidence"
      submitTestId="damage-report-evidence-submit" submitLabel="提交" submitting={submitting} error={error || undefined} onClose={onClose}
      validate={() => (photoUploading || videoUploading ? "照片或视频还在上传，请稍候。"
        : photos.length + videos.length === 0 ? "请至少上传一张现场照片或一段现场视频。" : null)}
      onSubmit={() => onSubmit({ photo_attachment_ids: photos.map((file) => file.id), video_attachment_ids: videos.map((file) => file.id) })}>
      <StoredWineEvidenceUpload api={api} label="照片" businessType="inventory_stock_adjustment" attachmentRole="photo" accept="image/*"
        files={photos} onChange={setPhotos} onUploadingChange={setPhotoUploading} testId="damage-report-evidence-photos" />
      <StoredWineEvidenceUpload api={api} label="视频" businessType="inventory_stock_adjustment" attachmentRole="video" accept="video/*"
        files={videos} onChange={setVideos} onUploadingChange={setVideoUploading} testId="damage-report-evidence-videos" />
    </FormModal>
  );
}

function CorrectionForm({ row, items, balances, submitting, error, onClose, onSubmit }: FormProps & Pick<Correction, "items" | "balances">) {
  const [replace, setReplace] = React.useState(row.canReplace);
  const [itemId, setItemId] = React.useState(row.itemId);
  const [next, setNext] = React.useState<DamageAmount>({ locationId: row.locationId, byVolume: row.volumeMl != null, amount: String(row.volumeMl ?? row.quantity) });
  const [reason, setReason] = React.useState("");
  // 先冲回原单再按新内容扣：原单扣掉的加回来，再比够不够。
  const restored = balances.filter((balance) => balance.itemId === itemId).map((balance) => (itemId === row.itemId && balance.locationId === row.locationId
    ? { ...balance, quantity: (balance.quantity ?? 0) + row.quantity, availableQuantity: (balance.availableQuantity ?? 0) + row.quantity,
      openedVolumeMl: (balance.openedVolumeMl ?? 0) + (row.volumeMl ?? 0) }
    : balance));
  const item = items.find((candidate) => candidate.id === itemId);
  const wrong = `${damageText(row.itemName, row)}，${damageLocationLabel(balances, row.locationId)}`;
  const right = replace
    ? `${damageText(item?.itemName ?? row.itemName, next.byVolume ? { volumeMl: next.amount } : { quantity: next.amount, unit: item?.unit })}，${damageLocationLabel(balances, next.locationId)}`
    : "整笔作废，不另登记";
  return (
    <GuidedFlowModal open title="更正报损" testId="damage-correct" submitTestId="damage-correct-submit" submitLabel="提交更正" submitting={submitting}
      error={error || undefined} onClose={onClose}
      onSubmit={() => onSubmit({ reason: reason.trim(), ...(replace ? { replacement: { item_id: itemId, location_id: next.locationId, ...damageAmountBody(next) } } : {}) })}
      steps={[{
        title: "更正内容",
        description: `原登记：${wrong}。提交后先把原单整笔冲回、库存恢复，原单留着并标为已更正。`,
        validate: () => (replace ? damageAmountError(next, restored) : null) ?? (reason.trim() ? null : "请填写更正理由。"),
        content: (
          <>
            <fieldset>
              <legend>更正方式</legend>
              <label><input type="radio" name="damage-correct-mode" data-testid="damage-correct-mode-replace" checked={replace} disabled={!row.canReplace} onChange={() => setReplace(true)} />改内容</label>
              <label><input type="radio" name="damage-correct-mode" data-testid="damage-correct-mode-void" checked={!replace} onChange={() => setReplace(false)} />整笔作废</label>
              {row.canReplace ? null : <div className="admin-muted-action">更正后的内容须由本店账号登记，请先整笔作废，再由本店重新登记。</div>}
            </fieldset>
            {replace ? (
              <>
                <label><span>物料</span><select data-testid="damage-correct-item" value={itemId} onChange={(event) => {
                  setItemId(event.target.value);
                  setNext({ locationId: "", byVolume: false, amount: next.byVolume ? "" : next.amount });
                }}>
                  {items.map((candidate) => <option key={candidate.id} value={candidate.id}>{candidate.itemName ?? candidate.itemCode}</option>)}
                </select></label>
                <DamageAmountFields testPrefix="damage-correct" balances={restored} value={next} onChange={setNext} />
              </>
            ) : null}
            <label><span>更正理由</span><input data-testid="damage-correct-reason" value={reason} onChange={(event) => setReason(event.target.value)} /></label>
          </>
        ),
      }]}
      summary={[{ label: "原登记", value: wrong }, { label: "更正后", value: right }, { label: "更正理由", value: reason.trim() }]}
    />
  );
}
