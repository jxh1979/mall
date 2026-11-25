// 文件版本：V0.01
// 第十八批 CX 段第 452 条 452-R1（BSM:1196「报损仅限两种情形：物品长时间存放过期，以及碰落等造成的损坏，两种情形均须留存视频与照片」；
// 第十八批裁决 14「高价值的报损、盘点差异、存酒作废，必须照片＋视频＋主管复核才生效；低价值的维持现状，即时生效。」；BSM:582 分步引导）：
// 库存台账「＋ 登记报损」。提交 POST /api/v1/inventory/stock-movements/damage（createTypedStockMovement 报损族），高价值与否由服务端当场判定、
// 前端不判；上传了的照片视频另作 evidence_attachment_ids 一并提交，低价值即时扣减时也随调整单与 damage 流水留存。
import React from "react";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { formatLocation } from "../i18n/locationLabels";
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
  onDone: (requestBody: Record<string, unknown>, result: unknown) => void | Promise<void>;
};

// 18CX 收尾复核（BSM:1196「两种情形均须留存视频与照片」）：表单只在打开期间挂载、关弹窗即丢弃，
// 关时还在传的照片视频迟到回来落在已卸载的旧表单上，不混进下一次登记。
export function InventoryDamageReportModal(props: Props) {
  return props.open ? <DamageReportForm {...props} /> : null;
}

function DamageReportForm({ api, item, balances, onClose, onDone }: Props) {
  const [locationId, setLocationId] = React.useState("");
  const [quantity, setQuantity] = React.useState("");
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
    if (!locationId) return "请选择报损库位。";
    if (!/^[1-9]\d*$/.test(quantity.trim())) return "报损数量须为正整数。";
    const available = balances.find((row) => row.locationId === locationId)?.availableQuantity ?? 0;
    if (Number(quantity.trim()) > available) return `可用库存不足：该库位可用 ${available}。`;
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
      from_location_id: locationId,
      items: [{ item_id: item.id, quantity: Number(quantity.trim()) }],
      operator_note: `${reasonType}：${note.trim()}`,
      ...(photoIds.length > 0 ? { photo_attachment_ids: photoIds } : {}),
      ...(videoIds.length > 0 ? { video_attachment_ids: videoIds } : {}),
      ...(photoIds.length + videoIds.length > 0 ? { evidence_attachment_ids: [...photoIds, ...videoIds] } : {}),
    };
    setSubmitting(true);
    setError("");
    try {
      const result = await api.post("/api/v1/inventory/stock-movements/damage", requestBody);
      await onDone(requestBody, result);
    } catch (submitError) {
      setError(submitError instanceof Error ? submitError.message : "报损登记失败");
    } finally {
      setSubmitting(false);
    }
  }

  const itemLabel = item ? item.itemName ?? item.itemCode ?? item.id : "未选择";
  // 18CX 推出项 §2-8（规矩 40）：按整个库房记的库位写库房名称（库存余额读取每行带 location_name），子库位照旧写编号。
  const placeLabel = (id: string) => balances.find((row) => row.locationId === id)?.locationName || formatLocation(id);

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
              <label><span>报损库位</span><select data-testid="inventory-damage-location" value={locationId} onChange={(event) => setLocationId(event.target.value)}>
                <option value="">请选择库位</option>
                {balances.filter((row) => row.locationId).map((row) => <option key={row.id} value={row.locationId}>{placeLabel(row.locationId!)}（余 {row.quantity ?? 0}）</option>)}
              </select></label>
              <label><span>报损数量</span><input data-testid="inventory-damage-quantity" type="number" min="1" step="1" value={quantity} onChange={(event) => setQuantity(event.target.value)} /></label>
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
          description: "高价值物品须同时上传照片和视频，经主管复核通过才扣减库存；存酒库房的报损经门店主管与财务审批后扣减；其余提交即扣减。",
          validate: () => (photoUploading || videoUploading ? "照片或视频还在上传，请稍候。" : null),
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
        { label: "报损库位", value: locationId ? placeLabel(locationId) : "未选择" },
        { label: "报损数量", value: quantity.trim() || "未填写" },
        { label: "报损情形", value: reasonType || "未选择" },
        { label: "情况说明", value: note.trim() || "未填写" },
        { label: "照片", value: `${photos.length} 个` },
        { label: "视频", value: `${videos.length} 个` },
      ]}
    />
  );
}
