// 文件版本：V0.03
// 第十八批 CX 段第 452 条 452-R1（BSM:1196「报损仅限两种情形：物品长时间存放过期，以及碰落等造成的损坏，两种情形均须留存视频与照片」；
// 第十八批裁决 14「高价值的报损、盘点差异、存酒作废，必须照片＋视频＋主管复核才生效；低价值的维持现状，即时生效。」；BSM:582 分步引导）：
// 库存台账「＋ 登记报损」。提交 POST /api/v1/inventory/stock-movements/damage（createTypedStockMovement 报损族），高价值与否由服务端当场判定；
// 上传了的照片视频另作 evidence_attachment_ids 一并提交，低价值即时扣减时也随调整单与 damage 流水留存。
// 第 570、571 条：已开瓶余量可按毫升报；选定库位当场告知高低价值，判为高价值而缺照片或视频的不让往下走。
import React from "react";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { formatLocation } from "../i18n/locationLabels";
import { HighValueHint, missingEvidence, type HighValueDecision } from "./HighValueHint";
import { StoredWineEvidenceUpload, type StoredWineEvidenceFile } from "./StoredWineEvidenceUpload";
import type { AdminApiClient, InventoryItemRow, StockBalanceRow } from "../types";

// BSM:1196「报损仅限两种情形」：情形写进原因前缀，流水类型统一为报损（damage）。
const DAMAGE_REASONS = ["长时间存放过期", "碰落等造成的损坏"];

type Props = {
  api: AdminApiClient;
  open: boolean;
  item: InventoryItemRow | null;
  /** 该物料的余额行：报损库位从中选。 */
  balances: StockBalanceRow[];
  onClose: () => void;
  /** notice：提交后库存扣没扣、下一步等谁。 */
  onDone: (requestBody: Record<string, unknown>, result: unknown, notice: string) => void | Promise<void>;
};

/** 报损的库位与数量：整瓶按瓶数，已开瓶余量按毫升，二选一。 */
export type DamageAmount = { locationId: string; byVolume: boolean; amount: string };

export const damageAmountBody = ({ byVolume, amount }: DamageAmount) => (byVolume ? { volume_ml: Number(amount.trim()) } : { quantity: Number(amount.trim()) });

export function damageText(name: string, { quantity, unit, volumeMl }: { quantity?: number | string | null; unit?: string | null; volumeMl?: number | string | null }): string {
  return volumeMl == null ? `${name} × ${quantity ?? "-"} ${unit ?? ""}` : `${name} 已开瓶余量 ${volumeMl} 毫升`;
}

// 18CX 推出项 §2-8（规矩 40）：按整个库房记的库位写库房名称（库存余额读取每行带 location_name），子库位照旧写编号。
export const damageLocationLabel = (balances: StockBalanceRow[], id: string) => balances.find((row) => row.locationId === id)?.locationName || formatLocation(id);

export function damageAmountError({ locationId, byVolume, amount }: DamageAmount, balances: StockBalanceRow[]): string | null {
  if (!locationId) return "请选择报损库位。";
  if (!/^[1-9]\d*$/.test(amount.trim())) return byVolume ? "报损毫升须为正整数。" : "报损数量须为正整数。";
  const row = balances.find((balance) => balance.locationId === locationId);
  const left = (byVolume ? row?.openedVolumeMl : row?.availableQuantity) ?? 0;
  if (Number(amount.trim()) <= left) return null;
  return byVolume ? `已开瓶余量不足：该库位余 ${left} 毫升。` : `可用库存不足：该库位可用 ${left}。`;
}

/** balances 只传所选物料的余额行。 */
export function DamageAmountFields({ testPrefix, balances, value, onChange }: { testPrefix: string; balances: StockBalanceRow[]; value: DamageAmount; onChange: (value: DamageAmount) => void }) {
  const openedAt = (id: string) => balances.find((row) => row.locationId === id)?.openedVolumeMl ?? 0;
  const opened = openedAt(value.locationId);
  return (
    <>
      <label><span>报损库位</span><select data-testid={`${testPrefix}-location`} value={value.locationId} onChange={(event) => {
        const locationId = event.target.value;
        onChange(value.byVolume && !openedAt(locationId) ? { locationId, byVolume: false, amount: "" } : { ...value, locationId });
      }}>
        <option value="">请选择库位</option>
        {balances.filter((row) => row.locationId).map((row) => <option key={row.id} value={row.locationId}>{damageLocationLabel(balances, row.locationId!)}（余 {row.quantity ?? 0}{row.openedVolumeMl ? `，已开瓶余 ${row.openedVolumeMl} 毫升` : ""}）</option>)}
      </select></label>
      <fieldset>
        <legend>报损内容</legend>
        <label><input type="radio" name={`${testPrefix}-unit`} data-testid={`${testPrefix}-by-bottle`} checked={!value.byVolume} onChange={() => onChange({ ...value, byVolume: false, amount: "" })} />整瓶</label>
        <label><input type="radio" name={`${testPrefix}-unit`} data-testid={`${testPrefix}-by-volume`} checked={value.byVolume} disabled={!opened} onChange={() => onChange({ ...value, byVolume: true, amount: "" })} />已开瓶余量（毫升）</label>
        {opened ? null : <div className="admin-muted-action">{value.locationId ? "该库位没有已开瓶余量" : "先选库位，才知道有没有已开瓶余量"}</div>}
      </fieldset>
      <label><span>{value.byVolume ? "报损毫升" : "报损数量"}</span><input data-testid={`${testPrefix}-${value.byVolume ? "volume" : "quantity"}`} type="number" min="1" step="1" value={value.amount} onChange={(event) => onChange({ ...value, amount: event.target.value })} /></label>
    </>
  );
}

// 18CX 收尾复核（BSM:1196「两种情形均须留存视频与照片」）：表单只在打开期间挂载、关弹窗即丢弃，
// 关时还在传的照片视频迟到回来落在已卸载的旧表单上，不混进下一次登记。
export function InventoryDamageReportModal(props: Props) {
  return props.open ? <DamageReportForm {...props} /> : null;
}

function DamageReportForm({ api, item, balances, onClose, onDone }: Props) {
  const [amount, setAmount] = React.useState<DamageAmount>({ locationId: "", byVolume: false, amount: "" });
  const [decision, setDecision] = React.useState<HighValueDecision | null>(null);
  const [reasonType, setReasonType] = React.useState("");
  const [note, setNote] = React.useState("");
  const [photos, setPhotos] = React.useState<StoredWineEvidenceFile[]>([]);
  const [videos, setVideos] = React.useState<StoredWineEvidenceFile[]>([]);
  const [photoUploading, setPhotoUploading] = React.useState(false);
  const [videoUploading, setVideoUploading] = React.useState(false);
  const [submitting, setSubmitting] = React.useState(false);
  const [error, setError] = React.useState("");

  function validate(): string | null {
    if (!item) return "请先在下方物料表选中要报损的物料。";
    const amountError = damageAmountError(amount, balances);
    if (amountError) return amountError;
    if (!reasonType) return "请选择报损情形。";
    if (!note.trim()) return "请填写情况说明。";
    return null;
  }

  async function submit() {
    if (!item) return;
    const photoIds = photos.map((file) => file.id);
    const videoIds = videos.map((file) => file.id);
    const requestBody: Record<string, unknown> = {
      idempotency_key: `admin-damage-report-${item.id}-${Date.now()}`,
      from_location_id: amount.locationId,
      items: [{ item_id: item.id, ...damageAmountBody(amount) }],
      operator_note: `${reasonType}：${note.trim()}`,
      ...(photoIds.length > 0 ? { photo_attachment_ids: photoIds } : {}),
      ...(videoIds.length > 0 ? { video_attachment_ids: videoIds } : {}),
      ...(photoIds.length + videoIds.length > 0 ? { evidence_attachment_ids: [...photoIds, ...videoIds] } : {}),
    };
    setSubmitting(true);
    setError("");
    try {
      const result = await api.post<{ status?: string }>("/api/v1/inventory/stock-movements/damage", requestBody);
      await onDone(requestBody, result, result.status === "completed" ? "库存已扣减，照片视频齐全并经财务确认后才能废弃。"
        : decision?.savedBottleStock ? "已提交，等门店主管与财务审批后扣减。" : "已提交，等主管复核后扣减。");
    } catch (submitError) {
      setError(submitError instanceof Error ? submitError.message : "报损登记失败");
    } finally {
      setSubmitting(false);
    }
  }

  const itemLabel = item ? item.itemName ?? item.itemCode ?? item.id : "未选择";

  return (
    <GuidedFlowModal
      open
      title="登记报损"
      testId="inventory-damage-guided"
      submitTestId="inventory-damage-submit"
      submitLabel="登记报损"
      submitting={submitting}
      error={error || undefined}
      onClose={onClose}
      onSubmit={() => void submit()}
      steps={[
        {
          title: "报损信息",
          description: `物料：${itemLabel}。报损仅限两种情形：长时间存放过期、碰落等造成的损坏。`,
          validate,
          content: (
            <>
              <DamageAmountFields testPrefix="inventory-damage" balances={balances} value={amount} onChange={setAmount} />
              {item && amount.locationId ? (
                <HighValueHint api={api} itemId={item.id} locationId={amount.locationId} onResolved={setDecision}
                  highText="须当场拍好照片和视频，经主管复核后才扣库存，最高权限本人办理的当场生效" lowText="提交即扣库存；照片视频可以稍后补，补齐并经财务确认后才能废弃"
                  savedBottleText="存酒库房的报损，经门店主管与财务审批后才扣库存，最高权限本人办理的当场生效" />
              ) : null}
              <label><span>报损情形</span><select data-testid="inventory-damage-reason-type" value={reasonType} onChange={(event) => setReasonType(event.target.value)}>
                <option value="">请选择报损情形</option>
                {DAMAGE_REASONS.map((reason) => <option key={reason} value={reason}>{reason}</option>)}
              </select></label>
              <label><span>情况说明</span><input data-testid="inventory-damage-note" value={note} onChange={(event) => setNote(event.target.value)} /></label>
            </>
          ),
        },
        {
          title: "照片与视频",
          description: "高价值物品的照片和视频缺一不可。",
          validate: () => (photoUploading || videoUploading ? "照片或视频还在上传，请稍候。" : missingEvidence(decision, photos, videos)),
          content: (
            <>
              <StoredWineEvidenceUpload api={api} label="照片" businessType="inventory_stock_adjustment" attachmentRole="photo" accept="image/*"
                files={photos} onChange={setPhotos} onUploadingChange={setPhotoUploading} testId="inventory-damage-photos" />
              <StoredWineEvidenceUpload api={api} label="视频" businessType="inventory_stock_adjustment" attachmentRole="video" accept="video/*"
                files={videos} onChange={setVideos} onUploadingChange={setVideoUploading} testId="inventory-damage-videos" />
            </>
          ),
        },
      ]}
      summary={[
        { label: "物料", value: itemLabel },
        { label: "报损库位", value: damageLocationLabel(balances, amount.locationId) },
        { label: "报损数量", value: amount.byVolume ? `已开瓶余量 ${amount.amount.trim()} 毫升` : amount.amount.trim() },
        { label: "报损情形", value: reasonType || "未选择" },
        { label: "情况说明", value: note.trim() || "未填写" },
        { label: "照片", value: `${photos.length} 个` },
        { label: "视频", value: `${videos.length} 个` },
      ]}
    />
  );
}
